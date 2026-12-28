package me.rerere.rikkihub.data.distill

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Pure engine for single-style revision methods:
 * - `condense` (精炼): deduplication, deletion, Markdown formatting, cross-block atomic groups,
 *   local recomputation, format preservation toggle, and Unicode visible code-point counting.
 * - `generalize` (化炼): dependency extraction with 5-field analysis and per-sentence toggle.
 * - `branch` (衍炼): semantic retention vs literal lock enforcement, conflict reporting,
 *   mother-style completion, and version/direction isolation.
 */
internal object ForgeRevision {
    private const val METHOD_CONDENSE = "condense"
    private const val METHOD_GENERALIZE = "generalize"
    private const val METHOD_BRANCH = "branch"
    private const val ACTION_REVISE = "revise"

    private const val MARK_LOCK = "lock"
    private const val MARK_DELETE = "delete"
    private const val MARK_KEEP = "keep"
    private const val MARK_COMMENT = "comment"

    private const val ITEM_GROUP = "group"
    private const val ITEM_DEPENDENCY = "dependency"
    private const val ITEM_CHANGE = "change"
    private const val ITEM_FINDING = "finding"
    private const val ITEM_UNASSIGNED = "unassigned"

    private const val DETAIL_METHOD = "method"
    private const val DETAIL_GRANULARITY = "granularity"
    private const val DETAIL_KEPT_IN = "keptIn"
    private const val DETAIL_IS_DELETE = "isDelete"
    private const val DETAIL_MERGED_OVERLAP = "mergedOverlap"
    private const val DETAIL_PRESERVE_MARKDOWN = "preserveMarkdown"
    private const val DETAIL_BEFORE_VISIBLE = "beforeVisibleCount"
    private const val DETAIL_AFTER_VISIBLE = "afterVisibleCount"
    private const val DETAIL_VISIBLE_DELTA = "visibleDelta"
    private const val DETAIL_COUNT_METRIC = "countMetric"
    private const val DETAIL_NOTES = "notes"

    private const val DETAIL_BEFORE = "before"
    private const val DETAIL_DEPENDENCY = "dependency"
    private const val DETAIL_CATEGORY = "category"
    private const val DETAIL_MECHANISM = "mechanism"
    private const val DETAIL_AFTER = "after"
    private const val DETAIL_LOST_TRAIT = "lostTrait"

    private const val DETAIL_STATUS = "status"
    private const val DETAIL_KEPT_CHECK = "keptCheck"
    private const val DETAIL_LOCK_VIOLATION = "lockViolation"
    private const val DETAIL_VIOLATED_LOCKS = "violatedLocks"
    private const val DETAIL_SUBTYPE = "subtype"
    private const val DETAIL_KEEP = "keep"
    private const val DETAIL_DIRECTION = "direction"
    private const val DETAIL_SOURCE_STYLE_ID = "sourceStyleId"
    private const val DETAIL_SOURCE_VERSION_ID = "sourceVersionId"
    private const val DETAIL_SOURCE_REVISION = "sourceRevision"

    private const val METRIC_VISIBLE_CODE_POINTS = "visible_code_points"
    private const val MIN_VERBATIM_LOCK_CHARS = 10

    private const val LOCATE_NOT_FOUND = -1
    private const val LOCATE_AMBIGUOUS = -2
    private const val LOCATE_LOCK_CONFLICT = -3
    private const val ESCAPED_CHAR_PLACEHOLDER = '\uE000'
    private const val CODE_SPAN_PLACEHOLDER = '\uE001'

    // Android ICU requires escaping literal '{' and '}' in regex patterns.
    private val BROKEN_JSON_ARRAY_START_REGEX = Regex("""^\[\s*(?:\{|"|\])""")
    private val BROKEN_JSON_FENCE_REGEX =
        Regex("""```[ \t]*(?:json\b|[\r\n]+\s*(?:\{|\[\s*(?:\{|")))""", RegexOption.IGNORE_CASE)
    private val BROKEN_JSON_OBJECT_KEY_REGEX = Regex("""\{\s*"[^"\n]{1,48}"\s*:""")
    private val BROKEN_JSON_KEY_FRAGMENT_REGEX =
        Regex("""(?:"groups"|"blocks"|"edits"|"changes"|"conflicts"|"keptChecks"|"keepChecks"|"dependencies")\s*:\s*\[""")

    private val FENCE_OPEN_REGEX = Regex("""^[ \t]*(`{3,}|~{3,})""")
    private val HR_LINE_REGEX = Regex("""^[ \t]*(?:[-*_][ \t]*){3,}$""")
    private val SETEXT_H1_LINE_REGEX = Regex("""^[ \t]*={3,}[ \t]*$""")
    private val TABLE_SEPARATOR_REGEX =
        Regex("""^[ \t]*\|?(?:[ \t]*:?-{3,}:?[ \t]*\|)+[ \t]*:?-{3,}:?[ \t]*\|?[ \t]*$""")
    private val TABLE_SINGLE_COL_SEP_REGEX = Regex("""^[ \t]*\|[ \t]*:?-{3,}:?[ \t]*\|[ \t]*$""")
    private val BLOCKQUOTE_PREFIX_REGEX = Regex("""^[ \t]*>[ \t]?""")
    private val ATX_HEADING_PREFIX_REGEX = Regex("""^[ \t]*#{1,6}[ \t]+""")
    private val ATX_HEADING_SUFFIX_REGEX = Regex("""[ \t]+#+[ \t]*$""")
    private val LIST_MARKER_PREFIX_REGEX = Regex("""^[ \t]*(?:[-*+•·][ \t]+|[0-9]+[.)、．][ \t]+)""")
    private val TASK_CHECKBOX_PREFIX_REGEX = Regex("""^\[[ xX]\][ \t]+""")
    private val MD_IMAGE_REGEX = Regex("""!\[([^\]]*)\]\([^)]*\)""")
    private val MD_LINK_REGEX = Regex("""\[([^\]]+)\]\([^)]*\)""")
    private val MD_AUTOLINK_REGEX = Regex("""<(https?://[^>\s]+)>""")
    private val MD_INLINE_CODE_REGEX = Regex("""(?<!`)(`+)(?!`)(.+?)(?<!`)\1(?!`)""")
    private val MD_STRONG_EM_STAR_REGEX = Regex("""\*\*\*([^*]+?)\*\*\*""")
    private val MD_STRONG_STAR_REGEX = Regex("""\*\*([^*]+?)\*\*""")
    private val MD_EM_STAR_REGEX = Regex("""(?<!\*)\*([^*\n]+?)\*(?!\*)""")
    private val MD_STRONG_EM_UNDER_REGEX = Regex("""(?<![A-Za-z0-9_])___([^_]+?)___(?![A-Za-z0-9_])""")
    private val MD_STRONG_UNDER_REGEX = Regex("""(?<![A-Za-z0-9_])__([^_]+?)__(?![A-Za-z0-9_])""")
    private val MD_EM_UNDER_REGEX = Regex("""(?<![A-Za-z0-9_])_([^_\n]+?)_(?![A-Za-z0-9_])""")
    private val MD_STRIKE_REGEX = Regex("""~~([^~]+?)~~""")
    private val MD_ESCAPED_CHAR_REGEX = Regex("""\\([\\`*_\{\}\[\]()#+\-.!~>|])""")
    private val OUTER_HEADING_PREFIX_REGEX =
        Regex("""^[ \t]*(?:#{1,6}[ \t]+(.+?)|(?:\*\*(.+?)\*\*)|(?:【(.+?)】)|(?:\[(.+?)\])|(?:「(.+?)」))[ \t]*$""")
    private val HEADING_PART_PREFIX_REGEX =
        Regex("""^(?:part[ \t]*[0-9０-９]+[ \t]*[·•:：\-—.\s]+|[0-9０-９]+[ \t]*[.)、．:：\s]+)""", RegexOption.IGNORE_CASE)

    // ---- Public internal API ----

    fun request(ctx: ForgeContext): ForgeRequest {
        val method = validateMethodAndAction(ctx)
        val original = ctx.styles.firstOrNull()
            ?: throw ForgeFailure(DistillErrorCodes.EMPTY_SOURCE, 400)
        val source = ctx.draft.sources.firstOrNull()
        val direction = resolveBranchDirection(ctx.draft)
        if (method == METHOD_BRANCH && direction.isEmpty()) {
            throw ForgeFailure("empty_direction", 400)
        }

        val scope = resolveAuthorizedScope(original, source, ctx.draft.marks)
        if (scope.editableParts.isEmpty()) {
            if (scope.wholeLockedBlocks.isNotEmpty() || scope.allAuthorizedLocked) {
                throw ForgeFailure("all_locked", 400)
            }
            throw ForgeFailure(DistillErrorCodes.NO_TARGET_BLOCKS, 400)
        }

        val useMarkers = method == METHOD_BRANCH || method == METHOD_CONDENSE
        val lockPlan = if (useMarkers && scope.editableParts.any { it.inlineLocks.isNotEmpty() }) {
            buildLockMarkerPlan(
                scope = scope,
                extraTexts = listOf(ctx.draft.direction, ctx.draft.keep, ctx.draft.feedback, ctx.draft.intent),
            )
        } else {
            LockMarkerPlan.EMPTY
        }

        val (system, user) = when (method) {
            METHOD_CONDENSE -> buildCondensePrompt(ctx, scope, lockPlan)
            METHOD_GENERALIZE -> buildGeneralizePrompt(ctx, scope)
            METHOD_BRANCH -> buildBranchPrompt(ctx, scope, lockPlan, direction)
            else -> throw ForgeFailure("unsupported_method", 400)
        }

        return ForgeRequest(
            kind = ACTION_REVISE,
            unitKey = "$ACTION_REVISE:$method",
            system = system,
            user = user,
            source = 1,
            target = original,
            parts = scope.editableParts.map { it.toEvidence() },
            locks = lockPlan.markerToText,
            lockWord = lockPlan.word.takeIf { it.isNotEmpty() },
        )
    }

    fun parse(ctx: ForgeContext, request: ForgeRequest, text: String): ForgeOutput {
        val method = validateMethodAndAction(ctx)
        val original = request.target ?: ctx.styles.firstOrNull()
            ?: throw ForgeFailure(DistillErrorCodes.EMPTY_SOURCE, 400)

        if (text.isBlank()) {
            return ForgeOutput(
                text = text,
                style = null,
                partial = true,
                warnings = listOf("empty_output"),
            )
        }

        val partSpecs = buildPartSpecs(original, request.parts)
        val markIndex = buildMarkIndex(original, partSpecs, ctx.draft.marks)
        val lockIndex = buildLockIndex(partSpecs, markIndex, request.locks, request.lockWord)

        return when (method) {
            METHOD_CONDENSE -> parseCondense(original, partSpecs, markIndex, lockIndex, text)
            METHOD_GENERALIZE -> parseGeneralize(original, partSpecs, markIndex, text)
            METHOD_BRANCH -> parseBranch(original, partSpecs, markIndex, lockIndex, text)
            else -> throw ForgeFailure("unsupported_method", 400)
        }
    }

    fun apply(
        original: ForgeStyle,
        items: List<ForgeItem>,
        selected: Set<String>,
        originalFormat: Boolean = false,
    ): ForgeStyle = applyInternal(
        original = original,
        items = items,
        selected = selected,
        originalFormat = originalFormat,
        forceBranch = false,
    )

    private fun applyInternal(
        original: ForgeStyle,
        items: List<ForgeItem>,
        selected: Set<String>,
        originalFormat: Boolean,
        forceBranch: Boolean,
    ): ForgeStyle {
        val selectedItems = items.filter { it.id in selected && it.patches.isNotEmpty() }
        val effectiveSelected = selectedItems.filter { item ->
            item.patches.any { it.before != it.after }
        }
        val patchesByBlock = LinkedHashMap<String, MutableList<ForgePatch>>()
        for (item in effectiveSelected) {
            for (patch in item.patches) {
                patchesByBlock.getOrPut(patch.blockId) { mutableListOf() }.add(patch)
            }
        }

        val enabledIds = original.blocks.filter { it.enabled }.groupingBy { it.id }.eachCount()
        if (patchesByBlock.keys.any { enabledIds[it] != 1 }) {
            throw ForgeFailure("patch_baseline_mismatch", 409)
        }

        val isCondense = items.any {
            it.kind == ITEM_GROUP || it.details[DETAIL_PRESERVE_MARKDOWN] == "true"
        }
        val isBranch = forceBranch || items.any {
            it.kind == ITEM_CHANGE || it.details[DETAIL_METHOD] == METHOD_BRANCH
        }
        val usePreserveFormat = !originalFormat && isCondense && effectiveSelected.isNotEmpty()

        if (effectiveSelected.isEmpty() && !isBranch) {
            val rendered = original.rendered.ifEmpty {
                DistillFormatRenderer.renderAssistantPreview(
                    blocks = original.blocks.map { it.toFormatInput() },
                    outputFormat = original.format,
                ).combinedText
            }
            return if (original.rendered == rendered) original else original.copy(rendered = rendered)
        }

        val nextFormat = if (usePreserveFormat) {
            original.format.copy(
                listStyle = DistillListStyle.PRESERVE,
                paragraphSpacing = DistillParagraphSpacing.PRESERVE,
            )
        } else {
            original.format
        }

        val nextBlocks = original.blocks.mapIndexed { index, block ->
            val rawPatches = patchesByBlock[block.id].orEmpty()
            val nextContent = if (!block.enabled || rawPatches.isEmpty()) {
                block.content
            } else {
                applyBlockPatchesDescending(block.content, rawPatches)
            }
            val nextOverride = if (usePreserveFormat && block.enabled && block.formatOverride != null) {
                block.formatOverride.copy(
                    listStyle = null,
                    paragraphSpacing = null,
                ).takeUnless { it.isEmpty }
            } else {
                block.formatOverride
            }
            val nextOrigin = if (isBranch) {
                branchOriginFor(original, block)
            } else {
                block.origin
            }
            block.copy(
                content = nextContent,
                orderIndex = index,
                formatOverride = nextOverride,
                origin = nextOrigin,
            )
        }

        val rendered = DistillFormatRenderer.renderAssistantPreview(
            blocks = nextBlocks.map { it.toFormatInput() },
            outputFormat = nextFormat,
        ).combinedText

        return if (isBranch) {
            original.copy(
                blocks = nextBlocks,
                format = nextFormat,
                styleId = null,
                versionId = null,
                revision = 0L,
                rendered = rendered,
            )
        } else {
            original.copy(
                blocks = nextBlocks,
                format = nextFormat,
                rendered = rendered,
            )
        }
    }

    // ---- Validation & Scope Resolution ----

    private fun validateMethodAndAction(ctx: ForgeContext): String {
        val method = ctx.method.trim()
        if (method != METHOD_CONDENSE && method != METHOD_GENERALIZE && method != METHOD_BRANCH) {
            throw ForgeFailure("unsupported_method", 400)
        }
        val action = ctx.command.action.trim()
        if (action.isNotEmpty() && action != ACTION_REVISE) {
            throw ForgeFailure("unsupported_action", 400)
        }
        return method
    }

    private fun resolveBranchDirection(draft: ForgeDraft): String =
        draft.direction.trim().ifEmpty { draft.intent.trim() }

    private data class SpanRange(val start: Int, val end: Int)

    private data class ResolvedMark(
        val blockId: String,
        val start: Int,
        val end: Int,
        val quote: String,
        val kind: String,
        val comment: String,
        val isWholeBlock: Boolean,
    )

    private data class EditablePart(
        val part: Int,
        val block: DistillBlock,
        val start: Int,
        val end: Int,
        val text: String,
        val isWholeBlock: Boolean,
        val inlineLocks: List<SpanRange>,
        val marks: List<ResolvedMark>,
    ) {
        fun toEvidence(): ForgeEvidence = ForgeEvidence(
            source = 1,
            blockId = block.id,
            quote = text,
            start = start,
            end = end,
            finding = if (isWholeBlock) "whole" else "range",
        )
    }

    private data class LockedReadOnlySlice(
        val block: DistillBlock,
        val start: Int,
        val end: Int,
        val text: String,
        val isWholeBlock: Boolean,
    )

    private data class AuthorizedScope(
        val original: ForgeStyle,
        val editableParts: List<EditablePart>,
        val wholeLockedBlocks: List<LockedReadOnlySlice>,
        val allAuthorizedLocked: Boolean,
    )

    private fun resolveAuthorizedScope(
        original: ForgeStyle,
        source: ForgeSource?,
        marks: List<ForgeSpan>,
    ): AuthorizedScope {
        val allowedIds = source?.blockIds?.filterTo(LinkedHashSet()) { it.isNotBlank() }
        val authorizedBlocks = original.blocks.filter { block ->
            block.enabled && (allowedIds == null || block.id in allowedIds)
        }
        if (authorizedBlocks.isEmpty()) {
            return AuthorizedScope(original, emptyList(), emptyList(), allAuthorizedLocked = false)
        }

        val authorizedById = authorizedBlocks.associateBy { it.id }
        val marksByBlock = LinkedHashMap<String, MutableList<ResolvedMark>>()
        for (mark in marks) {
            val block = authorizedById[mark.blockId] ?: continue
            val resolved = resolveSpan(block.content, mark, allowWholeBlock = true)
            if (resolved == null) {
                if (mark.kind == MARK_LOCK && block.content.isNotEmpty()) throw ForgeFailure("lock_out_of_sync", 409)
                continue
            }
            marksByBlock.getOrPut(block.id) { mutableListOf() }.add(resolved)
        }

        val explicitRangesByBlock = LinkedHashMap<String, MutableList<SpanRange>>()
        val hasExplicitRanges = source != null && source.ranges.isNotEmpty()
        if (hasExplicitRanges) {
            for (range in source.ranges) {
                val block = authorizedById[range.blockId] ?: throw ForgeFailure(DistillErrorCodes.RANGES_NEED_REVIEW, 409)
                val resolved = resolveSpan(block.content, range, allowWholeBlock = false)
                    ?: throw ForgeFailure(DistillErrorCodes.RANGES_NEED_REVIEW, 409)
                if (resolved.start < resolved.end) {
                    explicitRangesByBlock.getOrPut(block.id) { mutableListOf() }
                        .add(SpanRange(resolved.start, resolved.end))
                }
            }
        }

        val editableParts = ArrayList<EditablePart>()
        val lockedSlices = ArrayList<LockedReadOnlySlice>()
        var hadAuthorizedText = false

        for (block in authorizedBlocks) {
            if (block.content.isBlank()) continue
            val blockMarks = marksByBlock[block.id].orEmpty()
            val wholeLocked = blockMarks.any { it.kind == MARK_LOCK && it.isWholeBlock }
            val inlineLockRanges = mergeIntervals(
                blockMarks
                    .filter { it.kind == MARK_LOCK && !it.isWholeBlock && it.start < it.end }
                    .map { SpanRange(it.start, it.end) },
            )
            val keepRanges = mergeIntervals(
                blockMarks
                    .filter { it.kind == MARK_KEEP && it.start < it.end }
                    .map { SpanRange(it.start, it.end) },
            )

            val candidateRanges = if (hasExplicitRanges) {
                val raw = explicitRangesByBlock[block.id].orEmpty()
                if (raw.isEmpty()) continue
                mergeIntervals(raw)
            } else {
                listOf(SpanRange(0, block.content.length))
            }

            for (range in candidateRanges) {
                val rawSliceText = block.content.substring(range.start, range.end)
                if (rawSliceText.isBlank()) continue
                hadAuthorizedText = true

                if (wholeLocked) {
                    lockedSlices.add(
                        LockedReadOnlySlice(
                            block = block,
                            start = range.start,
                            end = range.end,
                            text = rawSliceText,
                            isWholeBlock = range.start == 0 && range.end == block.content.length,
                        ),
                    )
                    continue
                }

                // Locks covering the entire selected range keep the slice read-only;
                // locks crossing a selection boundary trim the editable edge so locked text stays verbatim in place.
                val coveredByLock = inlineLockRanges.any { it.start <= range.start && it.end >= range.end }
                if (coveredByLock) {
                    lockedSlices.add(
                        LockedReadOnlySlice(
                            block = block,
                            start = range.start,
                            end = range.end,
                            text = rawSliceText,
                            isWholeBlock = false,
                        ),
                    )
                    continue
                }

                var effStart = range.start
                var effEnd = range.end
                for (lock in inlineLockRanges) {
                    if (lock.start < effStart && lock.end > effStart) {
                        effStart = maxOf(effStart, lock.end)
                    }
                    if (lock.start < effEnd && lock.end > effEnd) {
                        effEnd = minOf(effEnd, lock.start)
                    }
                }
                if (effStart >= effEnd || block.content.substring(effStart, effEnd).isBlank()) {
                    lockedSlices.add(
                        LockedReadOnlySlice(
                            block = block,
                            start = range.start,
                            end = range.end,
                            text = rawSliceText,
                            isWholeBlock = false,
                        ),
                    )
                    continue
                }

                val sliceText = block.content.substring(effStart, effEnd)
                val containedLocks = inlineLockRanges.filter { it.start >= effStart && it.end <= effEnd }
                val fullyLocked = containedLocks.size == 1 &&
                    containedLocks[0].start == effStart &&
                    containedLocks[0].end == effEnd
                if (fullyLocked) {
                    lockedSlices.add(
                        LockedReadOnlySlice(
                            block = block,
                            start = effStart,
                            end = effEnd,
                            text = sliceText,
                            isWholeBlock = false,
                        ),
                    )
                    continue
                }

                val partMarks = blockMarks.mapNotNull { mark ->
                    if (mark.kind == MARK_LOCK) return@mapNotNull null
                    if (mark.kind == MARK_DELETE) {
                        if (mark.isWholeBlock) {
                            if (inlineLockRanges.isNotEmpty() || keepRanges.isNotEmpty()) return@mapNotNull null
                        } else if (overlapsRanges(mark.start, mark.end, inlineLockRanges) ||
                            overlapsRanges(mark.start, mark.end, keepRanges)
                        ) {
                            return@mapNotNull null
                        }
                    }
                    if (mark.isWholeBlock) {
                        mark.copy(start = effStart, end = effEnd, quote = sliceText)
                    } else if (mark.start >= effStart && mark.end <= effEnd) {
                        mark
                    } else {
                        // Do not clip a mark crossing the selection boundary.
                        null
                    }
                }

                editableParts.add(
                    EditablePart(
                        part = editableParts.size + 1,
                        block = block,
                        start = effStart,
                        end = effEnd,
                        text = sliceText,
                        isWholeBlock = effStart == 0 && effEnd == block.content.length,
                        inlineLocks = containedLocks,
                        marks = partMarks,
                    ),
                )
            }
        }

        return AuthorizedScope(
            original = original,
            editableParts = editableParts,
            wholeLockedBlocks = lockedSlices,
            allAuthorizedLocked = hadAuthorizedText && editableParts.isEmpty() && lockedSlices.isNotEmpty(),
        )
    }

    private fun resolveSpan(
        content: String,
        span: ForgeSpan,
        allowWholeBlock: Boolean,
    ): ResolvedMark? {
        if (content.isEmpty()) return null
        val isEmptyRange = (span.start <= 0 && span.end <= 0 && span.quote.isEmpty()) ||
            (span.start < 0 && span.quote.isEmpty())
        if (isEmptyRange) {
            if (!allowWholeBlock) return null
            return ResolvedMark(
                blockId = span.blockId,
                start = 0,
                end = content.length,
                quote = content,
                kind = span.kind.ifBlank { MARK_LOCK },
                comment = span.comment.trim(),
                isWholeBlock = true,
            )
        }

        val hasExplicitOffsets = span.start >= 0 && span.end >= 0 && span.start != span.end
        var start = -1
        var end = -1
        if (hasExplicitOffsets) {
            val rawStart = minOf(span.start, span.end)
            val rawEnd = maxOf(span.start, span.end)
            if (rawStart < content.length && rawEnd > 0) {
                val clampedStart = rawStart.coerceIn(0, content.length)
                val clampedEnd = rawEnd.coerceIn(clampedStart, content.length)
                start = DistillEditing.snapSurrogateOffset(content, clampedStart, biasForward = false)
                end = DistillEditing.snapSurrogateOffset(content, clampedEnd, biasForward = true)
            }
        }

        if (start in 0 until end) {
            if (span.quote.isNotEmpty() && content.substring(start, end) != span.quote) {
                val relocated = singleOccurrence(content, span.quote) ?: return null
                start = relocated
                end = relocated + span.quote.length
            }
        } else if (span.quote.isNotEmpty()) {
            val located = singleOccurrence(content, span.quote) ?: return null
            start = located
            end = located + span.quote.length
        } else {
            return null
        }

        if (start < 0 || start >= end || end > content.length) return null
        val exactQuote = content.substring(start, end)
        return ResolvedMark(
            blockId = span.blockId,
            start = start,
            end = end,
            quote = exactQuote,
            kind = span.kind.ifBlank { MARK_LOCK },
            comment = span.comment.trim(),
            isWholeBlock = false,
        )
    }

    private fun mergeIntervals(ranges: List<SpanRange>): List<SpanRange> {
        if (ranges.size <= 1) return ranges
        val sorted = ranges.sortedWith(compareBy<SpanRange>({ it.start }, { it.end }))
        val merged = ArrayList<SpanRange>(sorted.size)
        for (range in sorted) {
            val last = merged.lastOrNull()
            if (last != null && range.start <= last.end) {
                merged[merged.lastIndex] = SpanRange(last.start, maxOf(last.end, range.end))
            } else {
                merged.add(range)
            }
        }
        return merged
    }

    // ---- Lock Markers (DistillFurnaceEngine compatible semantics) ----

    private data class LockMarkerEntry(
        val number: Int,
        val marker: String,
        val part: Int,
        val blockId: String,
        val text: String,
    )

    private data class LockMarkerPlan(
        val word: String,
        val entries: List<LockMarkerEntry>,
        val markedTextByPart: Map<Int, String>,
        val markerToText: Map<String, String>,
    ) {
        companion object {
            val EMPTY = LockMarkerPlan("", emptyList(), emptyMap(), emptyMap())
        }
    }

    private fun buildLockMarkerPlan(
        scope: AuthorizedScope,
        extraTexts: List<String>,
    ): LockMarkerPlan {
        val textsToAvoid = ArrayList<String>(scope.editableParts.size + scope.wholeLockedBlocks.size + extraTexts.size)
        scope.editableParts.forEach {
            textsToAvoid.add(it.block.title)
            textsToAvoid.add(it.text)
            it.marks.forEach { m -> textsToAvoid.add(m.comment) }
        }
        scope.wholeLockedBlocks.forEach {
            textsToAvoid.add(it.block.title)
            textsToAvoid.add(it.text)
        }
        extraTexts.filterTo(textsToAvoid) { it.isNotBlank() }

        val word = DistillLockMarkers.chooseWord(textsToAvoid)
        val entries = ArrayList<LockMarkerEntry>()
        val markedByPart = LinkedHashMap<Int, String>()
        val markerToText = LinkedHashMap<String, String>()

        for (part in scope.editableParts) {
            if (part.inlineLocks.isEmpty()) {
                markedByPart[part.part] = part.text
                continue
            }
            val sb = StringBuilder(part.text.length)
            var cursor = part.start
            for (lock in part.inlineLocks) {
                val number = entries.size + 1
                val token = DistillLockMarkers.marker(word, number)
                val lockedText = part.block.content.substring(lock.start, lock.end)
                entries.add(LockMarkerEntry(number, token, part.part, part.block.id, lockedText))
                markerToText[token] = lockedText
                sb.append(part.block.content, cursor, lock.start)
                sb.append(token)
                cursor = lock.end
            }
            sb.append(part.block.content, cursor, part.end)
            markedByPart[part.part] = sb.toString()
        }

        return LockMarkerPlan(
            word = word,
            entries = entries,
            markedTextByPart = markedByPart,
            markerToText = markerToText,
        )
    }

    // ---- Prompt Builders ----

    private fun buildCondensePrompt(
        ctx: ForgeContext,
        scope: AuthorizedScope,
        lockPlan: LockMarkerPlan,
    ): Pair<String, String> {
        val system = buildString {
            appendLine("你是文风提示词精炼助手。请对给定的编号片段做去重、合并、删减与可读的 Markdown 排版。")
            appendLine()
            appendLine("写作与整理原则：")
            appendLine("1. 保留平实表达与独有例句，不写何时使用、使用频率、适用题材或字数要求。")
            appendLine("2. 块正文可以使用小标题（### / ####）、列表、加粗强调和引文，但不要在正文开头重复外层类块标题，外层标题由程序统一输出。")
            appendLine("3. 尊重用户的「务必保留」与已锁定内容；用户圈定「拟删去」的部分如无冲突应予删除。")
            if (lockPlan.entries.isNotEmpty()) {
                val sample = DistillLockMarkers.marker(lockPlan.word, 1)
                appendLine("4. 正文中形如 $sample 的标记代表已锁定原句，请原样保留在所属片段中，不要改动、拆分、移动、重复或删除标记，也不要在局部补丁的 after 中新增锁定标记。")
            }
            appendLine()
            appendLine("输出格式要求：")
            appendLine("顶层另加 suggestedName，给成稿起一个十二字以内的短名，不沿用原名。")
            appendLine("只返回一个 JSON 对象，字段如下：")
            appendLine("""{"groups":[{"title":"简短说明","reason":"删并依据","keptIn":"重复合并时注明保留去向，如 part 1","edits":[{"part":1,"before":"原文精确片段","after":"替换后的 Markdown 片段；仅明确删除时设为空字符串并标 delete:true"}]}],"blocks":[{"part":1,"text":"仅当该块做了整块重排、无法拆成互不重叠局部补丁时，填写整块 Markdown 正文（不含外层类块标题）"}]}""")
            appendLine("- part 必须使用下方【可精炼片段】中的 1 起编号；跨块合并的删除与落点请放在同一个 group 的 edits 中，分别列出每个 part 的 before 与 after。")
            appendLine("- before 必须是对应 part 原文中唯一出现的精确子串；若原句在同一 part 中出现多次，请多带前后文使其唯一。")
            appendLine("- 明确删除某个片段时，将 after 设为空字符串 \"\" 并在该 edit 上设置 \"delete\":true；不需要改动的片段请省略。")
            appendLine("- 若无须修改，返回 {\"groups\":[],\"blocks\":[]}。")
        }.trim()

        val user = buildString {
            appendUserGuidance(ctx.draft, includeDirection = true)
            appendReadOnlyLocks(scope.wholeLockedBlocks)
            appendEditableParts(scope.editableParts, lockPlan, header = "【可精炼片段】")
            appendPartMarks(scope.editableParts)
            appendLockDefinitions(lockPlan)
        }.trim()

        return system to user
    }

    private fun buildGeneralizePrompt(
        ctx: ForgeContext,
        scope: AuthorizedScope,
    ): Pair<String, String> {
        val system = buildString {
            appendLine("你是文风提示词化炼助手。请从给定的编号片段中找出绑定了具体题材、时代、体裁、叙事情境或其他特定背景的表达，给出抽离背景后的通用写法。")
            appendLine()
            appendLine("判断与改写原则：")
            appendLine("1. 允许题材、时代、体裁、叙事情境并存，也可以提出其他合理的依赖类别。")
            appendLine("2. 人物名或具体物件出现本身不构成应当删除或改写的理由，只有当表述把写法绑死在特定背景时才提取。")
            appendLine("3. 抽象后的写法必须保留可操作的具体笔法，不要退化成「写得细腻」「生动自然」这类空泛说法。")
            appendLine("4. 不要把换场示例、依赖分析、适用场合、何时使用或字数要求写进 after 正文。")
            appendLine("5. 锁定原句和没有特定背景依赖的文字保持原样；若没有合适的依赖项，直接返回空列表。")
            appendLine()
            appendLine("输出格式要求：")
            appendLine("顶层另加 suggestedName，给成稿起一个十二字以内的短名，不沿用原名。")
            appendLine("只返回一个 JSON 对象，字段如下：")
            appendLine("""{"dependencies":[{"part":1,"before":"原文精确片段","dependency":"依赖对象（如：时代与物件：民国船票）","category":"genre|era|form|setting|other","mechanism":"这句写法原本如何起作用","after":"抽离背景后的替换写法","lostTrait":"抽离后会失去的辨识特征"}]}""")
            appendLine("- part 必须使用下方【待分析片段】中的 1 起编号；before 必须是该 part 原文中唯一出现的精确子串。")
            appendLine("- 若跨多个 part 存在同一处耦合，可用 edits:[{\"part\":1,\"before\":\"...\",\"after\":\"...\"}] 列出每个受影响的 part。")
            appendLine("- 若没有需要化炼的依赖项，返回 {\"dependencies\":[]}。")
        }.trim()

        val user = buildString {
            appendUserGuidance(ctx.draft, includeDirection = true)
            appendReadOnlyLocks(scope.wholeLockedBlocks)
            appendEditableParts(scope.editableParts, LockMarkerPlan.EMPTY, header = "【待分析片段】")
            appendInlineLocksNote(scope.editableParts)
            appendPartMarks(scope.editableParts)
        }.trim()

        return system to user
    }

    private fun buildBranchPrompt(
        ctx: ForgeContext,
        scope: AuthorizedScope,
        lockPlan: LockMarkerPlan,
        direction: String,
    ): Pair<String, String> {
        val system = buildString {
            appendLine("你是文风提示词衍炼助手。请以母本文风为基础，在遵守保留特征与字面锁定的前提下，按指定方向生成分支改写。")
            appendLine()
            appendLine("改编原则：")
            appendLine("1. 只输出需要随方向调整的编号片段；未涉及的片段直接省略，程序会自动用母本补齐。")
            appendLine("2. 区分语义约束与字面锁定：语义保留要求要在改写中落实并给出对照说明；字面锁定标记必须原样留在正文中，不得改动、重复或省略。")
            appendLine("3. 如果某条方向要求与保留特征或字面锁定互斥，不要违背锁定，只在 conflicts 中指出受影响的 part、冲突原因与调整建议。")
            appendLine("4. 成品正文直接写新的文风特征，严禁把方向说明、改动理由、与母本的对照、适用场合、使用频率或字数要求写入文风正文。")
            appendLine("5. 不要在正文开头重复外层类块标题。")
            if (lockPlan.entries.isNotEmpty()) {
                val sample = DistillLockMarkers.marker(lockPlan.word, 1)
                appendLine("6. 形如 $sample 的标记是已锁定的字面原句，请原样保留在所属片段中并让前后文字自然衔接，不要改动、移动、重复或省略。")
            }
            appendLine()
            appendLine("输出格式要求：")
            appendLine("顶层另加 suggestedName，给成稿起一个十二字以内的短名，不沿用原名。")
            appendLine("只返回一个 JSON 对象，字段如下：")
            appendLine("""{"edits":[{"part":1,"text":"该片段改写后的纯正文（不含外层标题与方向说明）","reason":"与母本的差异依据","kept":"保留特征在此处的落实说明"}],"conflicts":[{"part":2,"keep":"冲突的保留项或锁","direction":"冲突的方向要求","reason":"互斥原因与受影响范围","proposal":"建议如何修改方向或解除保留项"}],"keptChecks":[{"trait":"保留特征名称","status":"preserved|partial|conflict","note":"对照说明"}]}""")
            appendLine("- part 必须使用下方【母本可改片段】中的 1 起编号。")
        }.trim()

        val user = buildString {
            appendLine("【希望变化的方向（仅作改编指示，不要写入文风正文）】")
            appendLine(direction)
            appendLine()

            val keepText = ctx.draft.keep.trim()
            if (keepText.isNotEmpty()) {
                appendLine("【需要保留的特征（语义约束）】")
                appendLine(keepText)
                appendLine()
            }

            val extraFeedback = ctx.draft.feedback.trim()
            if (extraFeedback.isNotEmpty()) {
                appendLine("【补充说明（仅作参考，不要写入文风正文）】")
                appendLine(extraFeedback)
                appendLine()
            }

            appendReadOnlyLocks(scope.wholeLockedBlocks)
            appendEditableParts(scope.editableParts, lockPlan, header = "【母本可改片段】")
            appendPartMarks(scope.editableParts)
            appendLockDefinitions(lockPlan)
        }.trim()

        return system to user
    }

    private fun StringBuilder.appendUserGuidance(draft: ForgeDraft, includeDirection: Boolean) {
        if (includeDirection) {
            val dir = draft.direction.trim().ifEmpty { draft.intent.trim() }
            if (dir.isNotEmpty()) {
                appendLine("【附加要求（仅作参考，不要写入文风正文）】")
                appendLine(dir)
                appendLine()
            }
        }
        val keep = draft.keep.trim()
        if (keep.isNotEmpty()) {
            appendLine("【需要保留的特征】")
            appendLine(keep)
            appendLine()
        }
        val feedback = draft.feedback.trim()
        if (feedback.isNotEmpty()) {
            appendLine("【补充说明（仅作参考，不要写入文风正文）】")
            appendLine(feedback)
            appendLine()
        }
    }

    private fun StringBuilder.appendReadOnlyLocks(lockedSlices: List<LockedReadOnlySlice>) {
        if (lockedSlices.isEmpty()) return
        appendLine("【已锁定内容（只读，禁止改动）】")
        for (slice in lockedSlices) {
            val tag = if (slice.isWholeBlock) "已锁定" else "选段，已锁定"
            appendLine("## ${slice.block.title}（$tag）")
            appendLine(slice.text)
            appendLine()
        }
    }

    private fun StringBuilder.appendEditableParts(
        parts: List<EditablePart>,
        lockPlan: LockMarkerPlan,
        header: String,
    ) {
        appendLine(header)
        for (part in parts) {
            val scopeTag = if (part.isWholeBlock) "" else "（选段）"
            appendLine("### part ${part.part} · ${part.block.title}$scopeTag")
            appendLine(lockPlan.markedTextByPart[part.part] ?: part.text)
            appendLine()
        }
    }

    private fun StringBuilder.appendInlineLocksNote(parts: List<EditablePart>) {
        val lockedItems = parts.flatMap { part ->
            part.inlineLocks.map { lock ->
                part.part to part.block.content.substring(lock.start, lock.end)
            }
        }
        if (lockedItems.isEmpty()) return
        appendLine("【已锁定原句（禁止改动或删除）】")
        for ((partNo, quote) in lockedItems) {
            appendLine("- part $partNo：$quote")
        }
        appendLine()
    }

    private fun StringBuilder.appendPartMarks(parts: List<EditablePart>) {
        val keeps = ArrayList<Pair<Int, ResolvedMark>>()
        val deletes = ArrayList<Pair<Int, ResolvedMark>>()
        val comments = ArrayList<Pair<Int, ResolvedMark>>()
        for (part in parts) {
            for (mark in part.marks) {
                when (mark.kind) {
                    MARK_KEEP -> keeps.add(part.part to mark)
                    MARK_DELETE -> deletes.add(part.part to mark)
                    MARK_COMMENT -> comments.add(part.part to mark)
                }
            }
        }
        if (keeps.isNotEmpty()) {
            appendLine("【用户圈定：务必保留】")
            for ((partNo, mark) in keeps) {
                val note = mark.comment.takeIf { it.isNotEmpty() }?.let { "（备注：$it）" }.orEmpty()
                val label = if (mark.isWholeBlock) "（整块）" else "：${mark.quote}"
                appendLine("- part $partNo$label$note")
            }
            appendLine()
        }
        if (deletes.isNotEmpty()) {
            appendLine("【用户圈定：拟删去】")
            for ((partNo, mark) in deletes) {
                val note = mark.comment.takeIf { it.isNotEmpty() }?.let { "（备注：$it）" }.orEmpty()
                val label = if (mark.isWholeBlock) "（整块）" else "：${mark.quote}"
                appendLine("- part $partNo$label$note")
            }
            appendLine()
        }
        if (comments.isNotEmpty()) {
            appendLine("【用户批注】")
            for ((partNo, mark) in comments) {
                val quoteText = mark.quote.takeIf { it.isNotEmpty() && !mark.isWholeBlock }?.let { "「$it」" }.orEmpty()
                appendLine("- part $partNo $quoteText：${mark.comment}")
            }
            appendLine()
        }
    }

    private fun StringBuilder.appendLockDefinitions(lockPlan: LockMarkerPlan) {
        if (lockPlan.entries.isEmpty()) return
        appendLine("【标记对应的锁定文字】")
        for (entry in lockPlan.entries) {
            appendLine(entry.marker)
            appendLine(entry.text)
            appendLine()
        }
    }

    // ---- Parse Context Indices ----

    private data class PartSpec(
        val part: Int,
        val block: DistillBlock,
        val start: Int,
        val end: Int,
        val text: String,
        val isWholeBlock: Boolean,
    )

    private data class MarkIndex(
        val wholeLockedBlockIds: Set<String>,
        val lockRangesByBlock: Map<String, List<SpanRange>>,
        val keepRangesByBlock: Map<String, List<SpanRange>>,
        val deleteRangesByBlock: Map<String, List<SpanRange>>,
    )

    private data class LockIndex(
        val word: String?,
        val markerByNumber: Map<Int, LockMarkerEntry>,
        val entriesByPart: Map<Int, List<LockMarkerEntry>>,
    )

    private fun buildPartSpecs(original: ForgeStyle, requestParts: List<ForgeEvidence>): List<PartSpec> {
        val blockById = original.blocks.associateBy { it.id }
        val result = ArrayList<PartSpec>(requestParts.size)
        for ((index, ev) in requestParts.withIndex()) {
            val block = blockById[ev.blockId] ?: continue
            if (!block.enabled) continue
            val start = if (ev.start >= 0) {
                DistillEditing.snapSurrogateOffset(
                    block.content,
                    ev.start.coerceIn(0, block.content.length),
                    biasForward = false,
                )
            } else 0
            val end = if (ev.end >= start && ev.end <= block.content.length) {
                DistillEditing.snapSurrogateOffset(block.content, ev.end, biasForward = true)
            } else block.content.length
            val slice = if (start <= end && end <= block.content.length) {
                block.content.substring(start, end)
            } else {
                ev.quote
            }
            result.add(
                PartSpec(
                    part = index + 1,
                    block = block,
                    start = start,
                    end = end,
                    text = slice,
                    isWholeBlock = start == 0 && end == block.content.length,
                ),
            )
        }
        return result
    }

    private fun buildMarkIndex(
        original: ForgeStyle,
        partSpecs: List<PartSpec>,
        marks: List<ForgeSpan>,
    ): MarkIndex {
        val blockById = original.blocks.associateBy { it.id }
        val allowedBlockIds = partSpecs.mapTo(HashSet()) { it.block.id }
        val wholeLocked = HashSet<String>()
        val lockRanges = HashMap<String, MutableList<SpanRange>>()
        val keepRanges = HashMap<String, MutableList<SpanRange>>()
        val rawDeleteMarks = ArrayList<ResolvedMark>()

        for (mark in marks) {
            val block = blockById[mark.blockId] ?: continue
            if (!block.enabled) continue
            val resolved = resolveSpan(block.content, mark, allowWholeBlock = true)
            if (resolved == null) {
                if (mark.kind == MARK_LOCK && block.content.isNotEmpty()) throw ForgeFailure("lock_out_of_sync", 409)
                continue
            }
            when (resolved.kind) {
                MARK_LOCK -> {
                    if (resolved.isWholeBlock) {
                        wholeLocked.add(block.id)
                    } else if (block.id in allowedBlockIds) {
                        lockRanges.getOrPut(block.id) { mutableListOf() }
                            .add(SpanRange(resolved.start, resolved.end))
                    }
                }
                MARK_KEEP -> if (block.id in allowedBlockIds) {
                    keepRanges.getOrPut(block.id) { mutableListOf() }
                        .add(SpanRange(resolved.start, resolved.end))
                }
                MARK_DELETE -> if (block.id in allowedBlockIds) {
                    rawDeleteMarks.add(resolved)
                }
            }
        }

        val mergedLocks = lockRanges.mapValues { mergeIntervals(it.value) }
        val mergedKeeps = keepRanges.mapValues { mergeIntervals(it.value) }
        val deleteRanges = HashMap<String, MutableList<SpanRange>>()
        for (del in rawDeleteMarks) {
            if (del.blockId in wholeLocked) continue
            if (overlapsRanges(del.start, del.end, mergedLocks[del.blockId])) continue
            if (overlapsRanges(del.start, del.end, mergedKeeps[del.blockId])) continue
            deleteRanges.getOrPut(del.blockId) { mutableListOf() }
                .add(SpanRange(del.start, del.end))
        }

        return MarkIndex(
            wholeLockedBlockIds = wholeLocked,
            lockRangesByBlock = mergedLocks,
            keepRangesByBlock = mergedKeeps,
            deleteRangesByBlock = deleteRanges.mapValues { mergeIntervals(it.value) },
        )
    }

    private fun buildLockIndex(
        partSpecs: List<PartSpec>,
        markIndex: MarkIndex,
        requestLocks: Map<String, String>,
        requestLockWord: String?,
    ): LockIndex {
        if (requestLocks.isEmpty()) {
            return LockIndex(null, emptyMap(), emptyMap())
        }
        val word = requestLockWord ?: throw ForgeFailure("lock_out_of_sync", 409)
        val exact = DistillLockMarkers.exactMarker(word)

        // Deterministically map markers to parts matching request() order, falling back to unique match if synthetic.
        val expectedSlots = ArrayList<Triple<Int, String, String>>()
        for (spec in partSpecs) {
            val locks = markIndex.lockRangesByBlock[spec.block.id].orEmpty()
                .filter { it.start >= spec.start && it.end <= spec.end }
            for (lock in locks) {
                if (lock.start < lock.end) {
                    expectedSlots.add(Triple(spec.part, spec.block.id, spec.block.content.substring(lock.start, lock.end)))
                }
            }
        }

        val markerByNumber = LinkedHashMap<Int, LockMarkerEntry>()
        val entriesByPart = LinkedHashMap<Int, MutableList<LockMarkerEntry>>()

        for ((token, lockedText) in requestLocks) {
            val match = exact.matchEntire(token) ?: continue
            val number = DistillLockMarkers.number(match)
            val slot = expectedSlots.getOrNull(number - 1)?.takeIf { it.third == lockedText }
            val inferredSpec = if (slot == null && lockedText.isNotEmpty()) {
                partSpecs.singleOrNull { lockedText in it.text }
            } else {
                null
            }
            val entry = LockMarkerEntry(
                number = number,
                marker = token,
                part = slot?.first ?: inferredSpec?.part ?: 0,
                blockId = slot?.second ?: inferredSpec?.block?.id.orEmpty(),
                text = lockedText,
            )
            markerByNumber[number] = entry
            if (entry.part > 0) {
                entriesByPart.getOrPut(entry.part) { mutableListOf() }.add(entry)
            }
        }

        return LockIndex(
            word = word,
            markerByNumber = markerByNumber,
            entriesByPart = entriesByPart,
        )
    }

    // ---- Method 1: Condense Parser ----

    private data class CandidateGroup(
        val title: String,
        val reason: String,
        val keptIn: String,
        val isDelete: Boolean,
        val patches: List<ForgePatch>,
        val details: Map<String, String> = emptyMap(),
    )

    private fun parseCondense(
        original: ForgeStyle,
        partSpecs: List<PartSpec>,
        markIndex: MarkIndex,
        lockIndex: LockIndex,
        rawText: String,
    ): ForgeOutput {
        val warnings = ArrayList<String>()
        val partByNo = partSpecs.associateBy { it.part }
        val json = DistillAdjustmentEngine.extractStructuredJson(rawText)

        if (json == null) {
            return parseCondenseFallbackHeadings(original, partSpecs, markIndex, lockIndex, rawText, warnings)
        }

        val rootObj = json as? JsonObject
        val groupsArray = when (json) {
            is JsonObject -> (json["groups"] as? JsonArray) ?: (json["items"] as? JsonArray)
            is JsonArray -> json
            else -> null
        }
        val blocksArray = rootObj?.get("blocks") as? JsonArray

        if (groupsArray == null && blocksArray == null) {
            warnings.add("missing_condense_payload")
            return unparseableOutput(rawText, warnings)
        }

        // 1. Parse optional whole-block preformatted Markdown blocks.
        val formattedBlocksByPart = LinkedHashMap<Int, String>()
        if (blocksArray != null) {
            for ((idx, el) in blocksArray.withIndex()) {
                val obj = el as? JsonObject ?: run {
                    warnings.add("invalid_block:$idx")
                    continue
                }
                val partNo = intField(obj, "part", "index") ?: run {
                    warnings.add("missing_block_part:$idx")
                    continue
                }
                val spec = partByNo[partNo] ?: run {
                    warnings.add("unknown_part:$partNo")
                    continue
                }
                if (isPartFullyLocked(spec, markIndex)) {
                    warnings.add("locked_part:$partNo")
                    continue
                }
                if (partNo in formattedBlocksByPart) {
                    warnings.add("duplicate_block_part:$partNo")
                    continue
                }
                val textPrim = obj["text"] as? JsonPrimitive ?: obj["content"] as? JsonPrimitive
                if (textPrim == null || !textPrim.isString) {
                    warnings.add("invalid_block_text:$partNo")
                    continue
                }
                val restored = restorePartLocks(
                    raw = textPrim.content,
                    spec = spec,
                    lockIndex = lockIndex,
                    markIndex = markIndex,
                    warnings = warnings,
                )
                if (restored.violation != null) {
                    warnings.add("block_lock_violation:$partNo:${restored.violation}")
                    continue
                }
                val cleaned = if (spec.isWholeBlock) {
                    stripDuplicateOuterHeading(restored.text, spec.block.title, spec.part)
                } else {
                    restored.text
                }
                if (cleaned.isBlank()) {
                    if (overlapsRanges(spec.start, spec.end, markIndex.keepRangesByBlock[spec.block.id])) {
                        warnings.add("keep_conflict:${spec.block.id}")
                        continue
                    }
                    val explicitDel = boolField(obj, "delete") == true ||
                        isRangeCoveredByMarks(spec.block.id, spec.start, spec.end, markIndex.deleteRangesByBlock)
                    if (!explicitDel) {
                        warnings.add("implicit_block_delete_rejected:$partNo")
                        continue
                    }
                    formattedBlocksByPart[partNo] = ""
                } else if (cleaned != spec.text) {
                    formattedBlocksByPart[partNo] = cleaned
                }
            }
        }

        // 2. Parse granular patch groups (single-block or cross-block).
        val parsedGroups = ArrayList<CandidateGroup>()
        if (groupsArray != null) {
            for ((idx, el) in groupsArray.withIndex()) {
                val obj = el as? JsonObject ?: run {
                    warnings.add("invalid_group:$idx")
                    continue
                }
                val parsed = parsePatchGroupObject(
                    groupIndex = idx,
                    obj = obj,
                    partByNo = partByNo,
                    markIndex = markIndex,
                    lockIndex = lockIndex,
                    warnings = warnings,
                ) ?: continue
                parsedGroups.add(parsed)
            }
        }

        // 3. Reconcile overlapping groups and whole-block reformats into atomic pairwise-disjoint groups.
        val finalGroups = reconcileGroupsAndBlocks(
            groups = parsedGroups,
            partSpecs = partSpecs,
            formattedBlocksByPart = formattedBlocksByPart,
            warnings = warnings,
        )

        val items = finalGroups.mapIndexed { index, group ->
            buildCondenseForgeItem(index = index, group = group)
        }

        val allIds = items.mapTo(LinkedHashSet()) { it.id }
        val style = apply(original, items, allIds, originalFormat = false)
        return ForgeOutput(
            text = rawText,
            style = style,
            items = items,
            partial = warnings.isNotEmpty(),
            warnings = warnings,
        )
    }

    private fun parseCondenseFallbackHeadings(
        original: ForgeStyle,
        partSpecs: List<PartSpec>,
        markIndex: MarkIndex,
        lockIndex: LockIndex,
        rawText: String,
        warnings: MutableList<String>,
    ): ForgeOutput {
        val matchedParts = parseFallbackHeadingsParts(partSpecs, lockIndex, rawText, warnings)
            ?: return unparseableOutput(rawText, warnings)

        val items = ArrayList<ForgeItem>()
        for ((spec, content) in matchedParts) {
            if (isPartFullyLocked(spec, markIndex)) {
                warnings.add("locked_part:${spec.part}")
                continue
            }
            val restored = restorePartLocks(content, spec, lockIndex, markIndex, warnings)
            if (restored.violation != null) continue
            val cleaned = if (spec.isWholeBlock) {
                stripDuplicateOuterHeading(restored.text, spec.block.title, spec.part)
            } else {
                restored.text
            }
            if (cleaned == spec.text || cleaned.isBlank()) continue
            val patch = ForgePatch(spec.block.id, spec.start, spec.end, spec.text, cleaned)
            items.add(
                buildCondenseForgeItem(
                    index = items.size,
                    group = CandidateGroup(
                        title = spec.block.title,
                        reason = "",
                        keptIn = "",
                        isDelete = false,
                        patches = listOf(patch),
                        details = mapOf(DETAIL_GRANULARITY to "block"),
                    ),
                ),
            )
        }

        val allIds = items.mapTo(LinkedHashSet()) { it.id }
        val style = apply(original, items, allIds, originalFormat = false)
        return ForgeOutput(
            text = rawText,
            style = style,
            items = items,
            partial = true,
            warnings = warnings,
        )
    }

    private fun parseFallbackHeadingsParts(
        partSpecs: List<PartSpec>,
        lockIndex: LockIndex,
        rawText: String,
        warnings: MutableList<String>,
    ): List<Pair<PartSpec, String>>? {
        if (looksLikeBrokenJson(rawText)) {
            warnings.add("unparseable_output")
            return null
        }
        val canonical = normalizeLooseMarkers(rawText, lockIndex.word)
        // Use synthetic per-part IDs so multiple selected ranges in the same block never collide on block.id.
        val expected = partSpecs.map {
            DistillExpectedBlock("part:${it.part}", it.block.key, it.block.title, it.part)
        }
        val parsed = DistillPrompt.parseResultForExpectedBlocks(canonical, expected)
        if (parsed.matched.isEmpty()) {
            warnings.add("unparseable_output")
            return null
        }

        warnings.add("fallback_heading_parse")
        val specByPartId = partSpecs.associateBy { "part:${it.part}" }
        val seenParts = HashSet<Int>()
        val result = ArrayList<Pair<PartSpec, String>>(parsed.matched.size)
        for (matched in parsed.matched) {
            val spec = specByPartId[matched.blockId] ?: continue
            if (!seenParts.add(spec.part)) {
                warnings.add("duplicate_part:${spec.part}")
                continue
            }
            result.add(spec to matched.content)
        }
        return result
    }

    private fun looksLikeBrokenJson(rawText: String): Boolean {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith("{") || trimmed == "}") return true
        if (BROKEN_JSON_ARRAY_START_REGEX.containsMatchIn(trimmed)) return true
        if (BROKEN_JSON_FENCE_REGEX.containsMatchIn(trimmed)) return true
        if (BROKEN_JSON_OBJECT_KEY_REGEX.containsMatchIn(trimmed)) return true
        if (BROKEN_JSON_KEY_FRAGMENT_REGEX.containsMatchIn(trimmed)) return true
        return false
    }

    private fun buildCondenseForgeItem(index: Int, group: CandidateGroup): ForgeItem {
        val beforeCount = group.patches.sumOf { countVisibleCodePoints(it.before) }
        val afterCount = group.patches.sumOf { countVisibleCodePoints(it.after) }
        val delta = afterCount - beforeCount
        val deltaText = if (delta > 0) "+$delta" else delta.toString()
        val distinctBlocks = group.patches.map { it.blockId }.distinct()
        val granularity = group.details[DETAIL_GRANULARITY] ?: when {
            distinctBlocks.size > 1 -> "cross_block"
            else -> "span"
        }

        val details = LinkedHashMap<String, String>(group.details)
        details[DETAIL_METHOD] = METHOD_CONDENSE
        details[DETAIL_PRESERVE_MARKDOWN] = "true"
        details[DETAIL_GRANULARITY] = granularity
        details[DETAIL_IS_DELETE] = group.isDelete.toString()
        details[DETAIL_BEFORE_VISIBLE] = beforeCount.toString()
        details[DETAIL_AFTER_VISIBLE] = afterCount.toString()
        details[DETAIL_VISIBLE_DELTA] = deltaText
        details[DETAIL_COUNT_METRIC] = METRIC_VISIBLE_CODE_POINTS
        if (group.keptIn.isNotBlank()) {
            details[DETAIL_KEPT_IN] = group.keptIn
        }

        val evidence = group.patches.map { patch ->
            ForgeEvidence(
                source = 1,
                blockId = patch.blockId,
                quote = patch.before,
                start = patch.start,
                end = patch.end,
            )
        }
        val proposal = group.patches.joinToString("\n\n") { it.after }.trim()
        val title = group.title.ifBlank {
            group.patches.firstOrNull()?.before?.trim()?.take(28).orEmpty()
        }

        return ForgeItem(
            id = "grp-${index + 1}",
            kind = ITEM_GROUP,
            title = title,
            reason = group.reason,
            proposal = proposal,
            targets = distinctBlocks,
            evidence = evidence,
            patches = group.patches,
            details = details,
        )
    }

    // ---- Method 2: Generalize Parser ----

    private fun parseGeneralize(
        original: ForgeStyle,
        partSpecs: List<PartSpec>,
        markIndex: MarkIndex,
        rawText: String,
    ): ForgeOutput {
        val warnings = ArrayList<String>()
        val partByNo = partSpecs.associateBy { it.part }
        val json = DistillAdjustmentEngine.extractStructuredJson(rawText)
        if (json == null) {
            warnings.add("unparseable_output")
            return unparseableOutput(rawText, warnings)
        }

        val depArray = when (json) {
            is JsonObject -> (json["dependencies"] as? JsonArray)
                ?: (json["groups"] as? JsonArray)
                ?: (json["items"] as? JsonArray)
            is JsonArray -> json
            else -> null
        }
        if (depArray == null) {
            warnings.add("missing_dependencies_array")
            return unparseableOutput(rawText, warnings)
        }

        val parsedGroups = ArrayList<CandidateGroup>()
        for ((idx, el) in depArray.withIndex()) {
            val obj = el as? JsonObject ?: run {
                warnings.add("invalid_dependency:$idx")
                continue
            }
            val dependency = strField(obj, "dependency", "target", "dependsOn", "title")
            val category = strField(obj, "category", "type")
            val mechanism = strField(obj, "mechanism", "effect", "howItWorks", "reason")
            val lostTrait = strField(obj, "lostTrait", "lost_trait", "tradeoff", "loss")

            val parsed = parsePatchGroupObject(
                groupIndex = idx,
                obj = obj,
                partByNo = partByNo,
                markIndex = markIndex,
                lockIndex = LockIndex(null, emptyMap(), emptyMap()),
                warnings = warnings,
            ) ?: continue

            val details = LinkedHashMap<String, String>()
            details[DETAIL_METHOD] = METHOD_GENERALIZE
            if (category.isNotBlank()) details[DETAIL_CATEGORY] = category
            if (lostTrait.isNotBlank()) details[DETAIL_LOST_TRAIT] = lostTrait

            parsedGroups.add(
                parsed.copy(
                    title = dependency.ifBlank { parsed.title },
                    reason = mechanism.ifBlank { parsed.reason },
                    details = details,
                ),
            )
        }

        val resolvedGroups = reconcileGroupsAndBlocks(
            groups = parsedGroups,
            partSpecs = partSpecs,
            formattedBlocksByPart = emptyMap(),
            warnings = warnings,
        )

        val items = resolvedGroups.mapIndexed { index, group ->
            val distinctBlocks = group.patches.map { it.blockId }.distinct()
            val evidence = group.patches.map { patch ->
                ForgeEvidence(
                    source = 1,
                    blockId = patch.blockId,
                    quote = patch.before,
                    start = patch.start,
                    end = patch.end,
                )
            }
            val details = LinkedHashMap(group.details)
            details[DETAIL_METHOD] = METHOD_GENERALIZE
            details[DETAIL_BEFORE] = group.patches.joinToString("\n") { it.before }
            details[DETAIL_AFTER] = group.patches.joinToString("\n") { it.after }
            details[DETAIL_DEPENDENCY] = group.title
            details[DETAIL_MECHANISM] = group.reason
            details.putIfAbsent(DETAIL_LOST_TRAIT, "")

            ForgeItem(
                id = "dep-${index + 1}",
                kind = ITEM_DEPENDENCY,
                title = group.title.ifBlank {
                    group.patches.firstOrNull()?.before?.trim()?.take(28).orEmpty()
                },
                reason = group.reason,
                proposal = group.patches.joinToString("\n\n") { it.after },
                targets = distinctBlocks,
                evidence = evidence,
                patches = group.patches,
                details = details,
            )
        }

        val allIds = items.mapTo(LinkedHashSet()) { it.id }
        val style = apply(original, items, allIds, originalFormat = true)
        return ForgeOutput(
            text = rawText,
            style = style,
            items = items,
            partial = warnings.isNotEmpty(),
            warnings = warnings,
        )
    }

    // ---- Method 3: Branch Parser ----

    private fun parseBranch(
        original: ForgeStyle,
        partSpecs: List<PartSpec>,
        markIndex: MarkIndex,
        lockIndex: LockIndex,
        rawText: String,
    ): ForgeOutput {
        val warnings = ArrayList<String>()
        val partByNo = partSpecs.associateBy { it.part }
        val json = DistillAdjustmentEngine.extractStructuredJson(rawText)

        if (json == null) {
            return parseBranchFallbackHeadings(original, partSpecs, markIndex, lockIndex, rawText, warnings)
        }

        val rootObj = json as? JsonObject
        val editsArray = when (json) {
            is JsonObject -> (json["edits"] as? JsonArray) ?: (json["changes"] as? JsonArray)
            is JsonArray -> json
            else -> null
        }
        val conflictsArray = rootObj?.get("conflicts") as? JsonArray
        val keptChecksArray = (rootObj?.get("keptChecks") as? JsonArray)
            ?: (rootObj?.get("keepChecks") as? JsonArray)

        if (editsArray == null && conflictsArray == null && keptChecksArray == null) {
            warnings.add("missing_branch_payload")
            return unparseableOutput(rawText, warnings)
        }

        val items = ArrayList<ForgeItem>()
        val seenParts = HashSet<Int>()

        if (editsArray != null) {
            for ((idx, el) in editsArray.withIndex()) {
                val obj = el as? JsonObject ?: run {
                    warnings.add("invalid_edit:$idx")
                    continue
                }
                val partNo = intField(obj, "part", "index") ?: run {
                    warnings.add("missing_part:$idx")
                    continue
                }
                val spec = partByNo[partNo] ?: run {
                    warnings.add("unknown_part:$partNo")
                    continue
                }
                if (isPartFullyLocked(spec, markIndex)) {
                    warnings.add("locked_part:$partNo")
                    continue
                }
                if (!seenParts.add(partNo)) {
                    warnings.add("duplicate_part:$partNo")
                    continue
                }

                val textPrim = (obj["text"] as? JsonPrimitive) ?: (obj["after"] as? JsonPrimitive)
                if (textPrim == null || !textPrim.isString) {
                    warnings.add("invalid_text:$partNo")
                    continue
                }
                val reason = strField(obj, "reason", "diff", "explanation")
                val keptNote = strField(obj, "kept", "keepCheck", "preserved")

                val restored = restorePartLocks(
                    raw = textPrim.content,
                    spec = spec,
                    lockIndex = lockIndex,
                    markIndex = markIndex,
                    warnings = warnings,
                )
                var cleaned = if (spec.isWholeBlock) {
                    stripDuplicateOuterHeading(restored.text, spec.block.title, spec.part)
                } else {
                    restored.text
                }

                if (cleaned.isBlank()) {
                    if (overlapsRanges(spec.start, spec.end, markIndex.keepRangesByBlock[spec.block.id])) {
                        warnings.add("keep_conflict:${spec.block.id}")
                        continue
                    }
                    val explicitDel = boolField(obj, "delete") == true ||
                        isRangeCoveredByMarks(spec.block.id, spec.start, spec.end, markIndex.deleteRangesByBlock)
                    if (!explicitDel) {
                        warnings.add("implicit_delete_rejected:$partNo")
                        continue
                    }
                    cleaned = ""
                }

                val details = LinkedHashMap<String, String>()
                details[DETAIL_METHOD] = METHOD_BRANCH
                if (keptNote.isNotBlank()) details[DETAIL_KEPT_CHECK] = keptNote
                original.styleId?.takeIf { it.isNotBlank() }?.let { details[DETAIL_SOURCE_STYLE_ID] = it }
                original.versionId?.takeIf { it.isNotBlank() }?.let { details[DETAIL_SOURCE_VERSION_ID] = it }
                if (original.revision > 0L) details[DETAIL_SOURCE_REVISION] = original.revision.toString()

                val patches = if (restored.violation != null) {
                    details[DETAIL_STATUS] = "lock_violation"
                    details[DETAIL_LOCK_VIOLATION] = restored.violation
                    if (restored.violatedMarkers.isNotEmpty()) {
                        details[DETAIL_VIOLATED_LOCKS] = restored.violatedMarkers.joinToString(",")
                    }
                    emptyList()
                } else if (cleaned == spec.text) {
                    details[DETAIL_STATUS] = "unchanged"
                    emptyList()
                } else {
                    details[DETAIL_STATUS] = "changed"
                    listOf(ForgePatch(spec.block.id, spec.start, spec.end, spec.text, cleaned))
                }

                items.add(
                    ForgeItem(
                        id = "chg-${items.size + 1}",
                        kind = ITEM_CHANGE,
                        title = spec.block.title,
                        reason = reason,
                        proposal = cleaned,
                        targets = listOf(spec.block.id),
                        evidence = listOf(
                            ForgeEvidence(
                                source = 1,
                                blockId = spec.block.id,
                                quote = spec.text,
                                start = spec.start,
                                end = spec.end,
                            ),
                        ),
                        patches = patches,
                        details = details,
                    ),
                )
            }
        }

        if (conflictsArray != null) {
            var conflictCount = 0
            for (el in conflictsArray) {
                val obj = el as? JsonObject ?: continue
                val partNo = intField(obj, "part", "index")
                val spec = partNo?.let { partByNo[it] }
                val keepVal = strField(obj, "keep", "constraint", "lock")
                val dirVal = strField(obj, "direction", "conflict")
                val reason = strField(obj, "reason", "explanation")
                val proposal = strField(obj, "proposal", "suggestion")
                val quote = strField(obj, "quote")
                if (reason.isBlank() && keepVal.isBlank() && proposal.isBlank()) continue

                conflictCount++
                val details = LinkedHashMap<String, String>()
                details[DETAIL_METHOD] = METHOD_BRANCH
                details[DETAIL_SUBTYPE] = "constraint_conflict"
                if (keepVal.isNotBlank()) details[DETAIL_KEEP] = keepVal
                if (dirVal.isNotBlank()) details[DETAIL_DIRECTION] = dirVal

                val evidence = if (spec != null) {
                    val evQuote = quote.ifBlank { spec.text }
                    val located = if (quote.isNotBlank()) singleOccurrence(spec.text, quote) else 0
                    val evStart = if (located != null) spec.start + located else -1
                    val evEnd = if (located != null) evStart + evQuote.length else -1
                    listOf(
                        ForgeEvidence(
                            source = 1,
                            blockId = spec.block.id,
                            quote = evQuote,
                            start = evStart,
                            end = evEnd,
                        ),
                    )
                } else {
                    emptyList()
                }

                items.add(
                    ForgeItem(
                        id = "conflict-$conflictCount",
                        kind = ITEM_FINDING,
                        title = keepVal.ifBlank { spec?.block?.title.orEmpty() },
                        reason = reason,
                        proposal = proposal,
                        targets = listOfNotNull(spec?.block?.id),
                        evidence = evidence,
                        patches = emptyList(),
                        details = details,
                    ),
                )
            }
        }

        if (keptChecksArray != null) {
            var keepCount = 0
            for (el in keptChecksArray) {
                val obj = el as? JsonObject ?: continue
                val trait = strField(obj, "trait", "keep", "name")
                val status = strField(obj, "status").ifBlank { "preserved" }
                val note = strField(obj, "note", "reason", "detail")
                if (trait.isBlank() && note.isBlank()) continue

                keepCount++
                items.add(
                    ForgeItem(
                        id = "keep-$keepCount",
                        kind = ITEM_FINDING,
                        title = trait,
                        reason = note,
                        proposal = "",
                        targets = emptyList(),
                        evidence = emptyList(),
                        patches = emptyList(),
                        details = mapOf(
                            DETAIL_METHOD to METHOD_BRANCH,
                            DETAIL_SUBTYPE to "keep_check",
                            DETAIL_STATUS to status,
                        ),
                    ),
                )
            }
        }

        val applicableIds = items.filter { it.patches.isNotEmpty() }.mapTo(LinkedHashSet()) { it.id }
        val style = applyInternal(original, items, applicableIds, originalFormat = true, forceBranch = true)
        return ForgeOutput(
            text = rawText,
            style = style,
            items = items,
            partial = warnings.isNotEmpty(),
            warnings = warnings,
        )
    }

    private fun parseBranchFallbackHeadings(
        original: ForgeStyle,
        partSpecs: List<PartSpec>,
        markIndex: MarkIndex,
        lockIndex: LockIndex,
        rawText: String,
        warnings: MutableList<String>,
    ): ForgeOutput {
        val matchedParts = parseFallbackHeadingsParts(partSpecs, lockIndex, rawText, warnings)
            ?: return unparseableOutput(rawText, warnings)

        val items = ArrayList<ForgeItem>()
        for ((spec, content) in matchedParts) {
            if (isPartFullyLocked(spec, markIndex)) {
                warnings.add("locked_part:${spec.part}")
                continue
            }
            val restored = restorePartLocks(content, spec, lockIndex, markIndex, warnings)
            val cleaned = if (spec.isWholeBlock) {
                stripDuplicateOuterHeading(restored.text, spec.block.title, spec.part)
            } else {
                restored.text
            }
            if (cleaned.isBlank()) continue
            val details = LinkedHashMap<String, String>()
            details[DETAIL_METHOD] = METHOD_BRANCH
            val patches = if (restored.violation != null) {
                details[DETAIL_STATUS] = "lock_violation"
                details[DETAIL_LOCK_VIOLATION] = restored.violation
                if (restored.violatedMarkers.isNotEmpty()) {
                    details[DETAIL_VIOLATED_LOCKS] = restored.violatedMarkers.joinToString(",")
                }
                emptyList()
            } else if (cleaned == spec.text) {
                details[DETAIL_STATUS] = "unchanged"
                emptyList()
            } else {
                details[DETAIL_STATUS] = "changed"
                listOf(ForgePatch(spec.block.id, spec.start, spec.end, spec.text, cleaned))
            }
            items.add(
                ForgeItem(
                    id = "chg-${items.size + 1}",
                    kind = ITEM_CHANGE,
                    title = spec.block.title,
                    reason = "",
                    proposal = cleaned,
                    targets = listOf(spec.block.id),
                    evidence = listOf(
                        ForgeEvidence(
                            source = 1,
                            blockId = spec.block.id,
                            quote = spec.text,
                            start = spec.start,
                            end = spec.end,
                        ),
                    ),
                    patches = patches,
                    details = details,
                ),
            )
        }

        val applicableIds = items.filter { it.patches.isNotEmpty() }.mapTo(LinkedHashSet()) { it.id }
        val style = applyInternal(original, items, applicableIds, originalFormat = true, forceBranch = true)
        return ForgeOutput(
            text = rawText,
            style = style,
            items = items,
            partial = true,
            warnings = warnings,
        )
    }

    private fun branchOriginFor(original: ForgeStyle, block: DistillBlock): DistillBlockOrigin {
        val directStyleId = original.styleId?.takeIf { it.isNotBlank() }
        return if (directStyleId != null) {
            DistillBlockOrigin(
                templateBlockId = block.origin?.templateBlockId,
                sourceStyleId = directStyleId,
                sourceStyleName = original.name.ifBlank { block.origin?.sourceStyleName.orEmpty() },
                sourceBlockId = block.id,
            )
        } else {
            DistillBlockOrigin(
                templateBlockId = block.origin?.templateBlockId,
                sourceStyleId = block.origin?.sourceStyleId,
                sourceStyleName = block.origin?.sourceStyleName?.ifBlank { original.name } ?: original.name,
                sourceBlockId = block.origin?.sourceBlockId ?: block.id,
            )
        }
    }

    // ---- Shared Patch Group Parsing, Localization & Overlap Merging ----

    private data class RawPatchSpec(
        val partNo: Int,
        val before: String,
        val after: String,
        val explicitDelete: Boolean?,
        val prefix: String,
        val suffix: String,
        val occurrence: Int?,
    )

    private fun parsePatchGroupObject(
        groupIndex: Int,
        obj: JsonObject,
        partByNo: Map<Int, PartSpec>,
        markIndex: MarkIndex,
        lockIndex: LockIndex,
        warnings: MutableList<String>,
    ): CandidateGroup? {
        val title = strField(obj, "title", "label", "dependency")
        val reason = strField(obj, "reason", "mechanism", "explanation")
        val keptIn = strField(obj, "keptIn", "kept_in", "keepIn", "destination")
        val groupDelete = boolField(obj, "delete") ?: (strField(obj, "action", "kind").lowercase() == "delete").takeIf { it }

        val rawSpecs = extractRawPatchSpecs(obj, groupIndex, warnings) ?: return null
        if (rawSpecs.isEmpty()) return null

        val resolvedPatches = ArrayList<ForgePatch>(rawSpecs.size)
        var anyDelete = false

        for (raw in rawSpecs) {
            val spec = partByNo[raw.partNo]
            if (spec == null) {
                warnings.add("unknown_part:${raw.partNo}")
                return null
            }
            if (isPartFullyLocked(spec, markIndex)) {
                warnings.add("locked_part:${raw.partNo}")
                return null
            }
            if (raw.before.isEmpty()) {
                warnings.add("empty_before:part_${raw.partNo}")
                return null
            }

            // Reject any lock marker in before or after: local patches only touch unlocked spans and must never smuggle/duplicate locks.
            if (lockIndex.word != null && DistillLockMarkers.looseMarker(lockIndex.word).containsMatchIn(raw.before)) {
                warnings.add("lock_conflict:${spec.block.id}")
                return null
            }
            if (lockIndex.word != null && DistillLockMarkers.looseMarker(lockIndex.word).containsMatchIn(raw.after)) {
                warnings.add("lock_marker_in_patch:${spec.block.id}")
                return null
            }

            val lockRanges = markIndex.lockRangesByBlock[spec.block.id].orEmpty()
            val localOffset = locateBeforeInPart(
                spec = spec,
                before = raw.before,
                prefix = resolveContextMarkers(raw.prefix, spec.part, lockIndex),
                suffix = resolveContextMarkers(raw.suffix, spec.part, lockIndex),
                occurrence = raw.occurrence,
                lockRanges = lockRanges,
                usedLockMarkers = lockIndex.word != null,
            )
            when (localOffset) {
                LOCATE_NOT_FOUND -> {
                    warnings.add("unlocatable_before:part_${raw.partNo}")
                    return null
                }
                LOCATE_AMBIGUOUS -> {
                    warnings.add("ambiguous_before:part_${raw.partNo}")
                    return null
                }
                LOCATE_LOCK_CONFLICT -> {
                    warnings.add("lock_conflict:${spec.block.id}")
                    return null
                }
            }

            val absStart = spec.start + localOffset
            val absEnd = absStart + raw.before.length

            if (overlapsRanges(absStart, absEnd, lockRanges)) {
                warnings.add("lock_conflict:${spec.block.id}")
                return null
            }

            var finalAfter = raw.after
            if (spec.isWholeBlock && absStart == 0 && absEnd == spec.block.content.length && finalAfter.isNotBlank()) {
                finalAfter = stripDuplicateOuterHeading(finalAfter, spec.block.title, spec.part)
            }

            if (raw.before.isNotBlank() && finalAfter.isBlank()) {
                if (overlapsRanges(absStart, absEnd, markIndex.keepRangesByBlock[spec.block.id])) {
                    warnings.add("keep_conflict:${spec.block.id}")
                    return null
                }
                val userMarkedDelete = isRangeCoveredByMarks(spec.block.id, absStart, absEnd, markIndex.deleteRangesByBlock)
                val explicitFlag = raw.explicitDelete ?: groupDelete
                if (!userMarkedDelete && explicitFlag != true) {
                    warnings.add("implicit_delete_rejected:part_${raw.partNo}")
                    return null
                }
                finalAfter = ""
                anyDelete = true
            }

            if (finalAfter == raw.before) continue
            resolvedPatches.add(
                ForgePatch(
                    blockId = spec.block.id,
                    start = absStart,
                    end = absEnd,
                    before = raw.before,
                    after = finalAfter,
                ),
            )
        }

        if (resolvedPatches.isEmpty()) return null

        // Verify patches within the same group do not overlap each other on any block.
        if (hasInternalOverlap(resolvedPatches)) {
            warnings.add("internal_overlap:group_$groupIndex")
            return null
        }

        return CandidateGroup(
            title = title,
            reason = reason,
            keptIn = keptIn,
            isDelete = anyDelete || groupDelete == true,
            patches = resolvedPatches,
        )
    }

    private fun extractRawPatchSpecs(
        obj: JsonObject,
        groupIndex: Int,
        warnings: MutableList<String>,
    ): List<RawPatchSpec>? {
        val editsArray = (obj["edits"] as? JsonArray) ?: (obj["patches"] as? JsonArray)
        if (editsArray != null) {
            val specs = ArrayList<RawPatchSpec>(editsArray.size)
            for ((idx, el) in editsArray.withIndex()) {
                val editObj = el as? JsonObject ?: run {
                    warnings.add("invalid_edit:$groupIndex:$idx")
                    return null
                }
                val spec = parseSinglePatchObject(editObj, fallbackPart = null) ?: run {
                    warnings.add("invalid_edit_fields:$groupIndex:$idx")
                    return null
                }
                specs.add(spec)
            }
            return specs
        }

        val partsEl = obj["parts"]
        if (partsEl is JsonArray && partsEl.isNotEmpty()) {
            // Shape A: parts: [{"part": 1, "before": "...", "after": "..."}, ...]
            if (partsEl.first() is JsonObject) {
                val specs = ArrayList<RawPatchSpec>(partsEl.size)
                for ((idx, el) in partsEl.withIndex()) {
                    val partObj = el as? JsonObject ?: run {
                        warnings.add("invalid_part_entry:$groupIndex:$idx")
                        return null
                    }
                    val spec = parseSinglePatchObject(partObj, fallbackPart = null) ?: run {
                        warnings.add("invalid_part_fields:$groupIndex:$idx")
                        return null
                    }
                    specs.add(spec)
                }
                return specs
            }
            // Shape B: parts: [1] with flat before/after on group object.
            val partNos = partsEl.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
            if (partNos.size == 1) {
                val spec = parseSinglePatchObject(obj, fallbackPart = partNos[0]) ?: run {
                    warnings.add("invalid_group_fields:$groupIndex")
                    return null
                }
                return listOf(spec)
            }
            warnings.add("ambiguous_multi_part_flat_group:$groupIndex")
            return null
        }

        val singlePart = intField(obj, "part", "index") ?: run {
            warnings.add("missing_part:group_$groupIndex")
            return null
        }
        val spec = parseSinglePatchObject(obj, fallbackPart = singlePart) ?: run {
            warnings.add("invalid_group_fields:$groupIndex")
            return null
        }
        return listOf(spec)
    }

    private fun parseSinglePatchObject(obj: JsonObject, fallbackPart: Int?): RawPatchSpec? {
        val partNo = intField(obj, "part", "index") ?: fallbackPart ?: return null
        val beforePrim = (obj["before"] as? JsonPrimitive) ?: (obj["quote"] as? JsonPrimitive)
        val afterPrim = (obj["after"] as? JsonPrimitive) ?: (obj["text"] as? JsonPrimitive)
        if (beforePrim == null || !beforePrim.isString || afterPrim == null || !afterPrim.isString) {
            return null
        }
        return RawPatchSpec(
            partNo = partNo,
            before = beforePrim.content,
            after = afterPrim.content,
            explicitDelete = boolField(obj, "delete") ?: (strField(obj, "action").lowercase() == "delete").takeIf { it },
            prefix = strField(obj, "prefix", "contextBefore"),
            suffix = strField(obj, "suffix", "contextAfter"),
            occurrence = intField(obj, "occurrence"),
        )
    }

    /**
     * Resolve lock markers inside a context-only prefix/suffix hint (never used for replacement text).
     */
    private fun resolveContextMarkers(context: String, partNo: Int, lockIndex: LockIndex): String {
        val word = lockIndex.word ?: return context
        if (context.isEmpty() || !DistillLockMarkers.looseMarker(word).containsMatchIn(context)) return context
        val canonical = normalizeLooseMarkers(context, word)
        return DistillLockMarkers.exactMarker(word).replace(canonical) { m ->
            val entry = lockIndex.markerByNumber[DistillLockMarkers.number(m)]
            if (entry != null && entry.part == partNo) entry.text else m.value
        }
    }

    /**
     * Locate [before] verbatim inside [spec.text], excluding locked occurrences so duplicate text
     * alongside a locked copy still resolves cleanly to the unlocked occurrence.
     */
    private fun locateBeforeInPart(
        spec: PartSpec,
        before: String,
        prefix: String,
        suffix: String,
        occurrence: Int?,
        lockRanges: List<SpanRange>,
        usedLockMarkers: Boolean,
    ): Int {
        val partText = spec.text
        if (before == partText) {
            return if (overlapsRanges(spec.start, spec.end, lockRanges)) LOCATE_LOCK_CONFLICT else 0
        }
        val positions = ArrayList<Int>()
        var searchFrom = 0
        while (searchFrom <= partText.length - before.length) {
            val idx = partText.indexOf(before, searchFrom)
            if (idx < 0) break
            positions.add(idx)
            searchFrom = idx + 1
        }
        if (positions.isEmpty()) return LOCATE_NOT_FOUND

        val candidates = if (prefix.isNotEmpty() || suffix.isNotEmpty()) {
            val narrowed = positions.filter { pos ->
                val prefixOk = prefix.isEmpty() ||
                    (pos >= prefix.length && partText.regionMatches(pos - prefix.length, prefix, 0, prefix.length))
                val suffixPos = pos + before.length
                val suffixOk = suffix.isEmpty() ||
                    (suffixPos + suffix.length <= partText.length &&
                        partText.regionMatches(suffixPos, suffix, 0, suffix.length))
                prefixOk && suffixOk
            }
            if (narrowed.isEmpty()) return LOCATE_NOT_FOUND
            narrowed
        } else {
            positions
        }

        val unlocked = candidates.filter { pos ->
            !overlapsRanges(spec.start + pos, spec.start + pos + before.length, lockRanges)
        }
        if (unlocked.isEmpty()) return LOCATE_LOCK_CONFLICT

        if (occurrence != null) {
            val chosen = if (usedLockMarkers) {
                unlocked.getOrNull(occurrence - 1)
            } else {
                candidates.getOrNull(occurrence - 1)?.also { pos ->
                    if (overlapsRanges(spec.start + pos, spec.start + pos + before.length, lockRanges)) {
                        return LOCATE_LOCK_CONFLICT
                    }
                }
            }
            if (chosen != null) return chosen
        }

        if (unlocked.size == 1) return unlocked[0]
        return LOCATE_AMBIGUOUS
    }

    private fun hasInternalOverlap(patches: List<ForgePatch>): Boolean {
        val byBlock = patches.groupBy { it.blockId }
        for (list in byBlock.values) {
            if (list.size <= 1) continue
            val sorted = list.sortedWith(compareBy<ForgePatch>({ it.start }, { it.end }))
            for (i in 1 until sorted.size) {
                if (sorted[i].start < sorted[i - 1].end) return true
            }
        }
        return false
    }

    private fun partNoForPatch(patch: ForgePatch, partSpecs: List<PartSpec>): Int? =
        partSpecs.firstOrNull {
            it.block.id == patch.blockId && patch.start >= it.start && patch.end <= it.end
        }?.part

    private fun patchesConflict(a: ForgePatch, b: ForgePatch): Boolean =
        a.blockId == b.blockId &&
            a.start < b.end &&
            b.start < a.end &&
            !(a.start == b.start && a.end == b.end && a.before == b.before && a.after == b.after)

    /**
     * Reconcile patch groups and optional whole-part formatted blocks into pairwise non-overlapping
     * atomic groups:
     * - Groups conflicting on a part without whole-part replacement are dropped as whole groups (never half-applied).
     * - Parts with overlapping local patches or whole-part Markdown reformatting are promoted to whole-part patches,
     *   and every group touching a promoted part or overlapping another group is merged by connected component.
     * - Guarantees arbitrary subset selection in [apply] never throws `overlapping_patches`.
     */
    private fun reconcileGroupsAndBlocks(
        groups: List<CandidateGroup>,
        partSpecs: List<PartSpec>,
        formattedBlocksByPart: Map<Int, String>,
        warnings: MutableList<String>,
    ): List<CandidateGroup> {
        val partByNo = partSpecs.associateBy { it.part }
        val partOrder = partSpecs.withIndex().associate { (idx, spec) -> spec.part to idx }

        // Step 1: Reject whole groups that conflict on any part lacking a whole-part replacement.
        val accepted = ArrayList<CandidateGroup>(groups.size)
        val acceptedPatchesByUnbackedPart = HashMap<Int, MutableList<ForgePatch>>()
        for (group in groups) {
            var conflictBlockId: String? = null
            for (patch in group.patches) {
                val pNo = partNoForPatch(patch, partSpecs)
                if (pNo != null && pNo in formattedBlocksByPart) continue
                val key = pNo ?: -1
                val existing = acceptedPatchesByUnbackedPart[key].orEmpty()
                if (existing.any { patchesConflict(it, patch) }) {
                    conflictBlockId = patch.blockId
                    break
                }
            }
            if (conflictBlockId != null) {
                warnings.add("overlapping_group_skipped:$conflictBlockId")
                continue
            }
            accepted.add(group)
            for (patch in group.patches) {
                val pNo = partNoForPatch(patch, partSpecs)
                if (pNo != null && pNo in formattedBlocksByPart) continue
                acceptedPatchesByUnbackedPart.getOrPut(pNo ?: -1) { mutableListOf() }.add(patch)
            }
        }

        // Step 2: Decide which formattedBlocksByPart entries must be promoted to whole-part patches.
        val promotedParts = LinkedHashSet<Int>()
        val touchedParts = HashSet<Int>()
        for (group in accepted) {
            for (patch in group.patches) {
                partNoForPatch(patch, partSpecs)?.let(touchedParts::add)
            }
        }
        for ((partNo, formattedText) in formattedBlocksByPart) {
            val spec = partByNo[partNo] ?: continue
            if (partNo !in touchedParts) continue
            val localDeduped = accepted.flatMap { g ->
                g.patches.filter { partNoForPatch(it, partSpecs) == partNo }
            }.distinctBy { listOf(it.start, it.end, it.before, it.after) }

            if (hasInternalOverlap(localDeduped)) {
                promotedParts.add(partNo)
                warnings.add("overlapping_patches_merged:${spec.block.id}")
                continue
            }
            val relPatches = localDeduped.map { it.copy(start = it.start - spec.start, end = it.end - spec.start) }
            val patchedText = runCatching { applyBlockPatchesDescending(spec.text, relPatches) }.getOrNull()
            if (patchedText == null || patchedText.trim() != formattedText.trim()) {
                promotedParts.add(partNo)
            }
        }

        // Step 3: Union connected components across overlapping/shared patches and promoted parts.
        val resolved = ArrayList<CandidateGroup>()
        if (accepted.isNotEmpty()) {
            val parent = IntArray(accepted.size) { it }
            fun find(x: Int): Int {
                var cur = x
                while (parent[cur] != cur) {
                    parent[cur] = parent[parent[cur]]
                    cur = parent[cur]
                }
                return cur
            }
            fun union(a: Int, b: Int) {
                val ra = find(a)
                val rb = find(b)
                if (ra != rb) parent[rb] = ra
            }

            val promotedByGroup = accepted.map { group ->
                group.patches.mapNotNullTo(HashSet()) { p ->
                    partNoForPatch(p, partSpecs)?.takeIf { it in promotedParts }
                }
            }
            for (i in accepted.indices) {
                for (j in i + 1 until accepted.size) {
                    if (groupsOverlap(accepted[i], accepted[j]) ||
                        promotedByGroup[i].any { it in promotedByGroup[j] }
                    ) {
                        union(i, j)
                    }
                }
            }

            val components = LinkedHashMap<Int, MutableList<CandidateGroup>>()
            for (i in accepted.indices) {
                components.getOrPut(find(i)) { mutableListOf() }.add(accepted[i])
            }

            for (comp in components.values) {
                val compPromoted = comp.flatMapTo(LinkedHashSet()) { g ->
                    g.patches.mapNotNull { partNoForPatch(it, partSpecs) }.filter { it in promotedParts }
                }
                if (comp.size == 1 && compPromoted.isEmpty()) {
                    resolved.add(comp[0])
                    continue
                }
                val finalPatches = ArrayList<ForgePatch>()
                for (pNo in compPromoted) {
                    val spec = partByNo[pNo] ?: continue
                    val fmt = formattedBlocksByPart[pNo] ?: continue
                    if (fmt != spec.text) {
                        finalPatches.add(ForgePatch(spec.block.id, spec.start, spec.end, spec.text, fmt))
                    }
                }
                val nonPromotedPatches = comp.flatMap { g ->
                    g.patches.filter { partNoForPatch(it, partSpecs) !in compPromoted }
                }.distinctBy { listOf(it.blockId, it.start, it.end, it.before, it.after) }
                finalPatches.addAll(nonPromotedPatches)
                if (finalPatches.isEmpty()) continue

                finalPatches.sortWith(
                    compareBy<ForgePatch>(
                        { partOrder[partNoForPatch(it, partSpecs)] ?: Int.MAX_VALUE },
                        { it.start },
                        { it.end },
                    ),
                )

                val mergedTitle = comp.mapNotNull { it.title.takeIf(String::isNotBlank) }.distinct().joinToString("；")
                val mergedReason = comp.mapNotNull { it.reason.takeIf(String::isNotBlank) }.distinct().joinToString("；")
                val mergedKeptIn = comp.mapNotNull { it.keptIn.takeIf(String::isNotBlank) }.distinct().joinToString("；")
                val mergedDetails = LinkedHashMap<String, String>()
                val mergedCategories = comp.mapNotNull { it.details[DETAIL_CATEGORY]?.takeIf(String::isNotBlank) }.distinct()
                if (mergedCategories.isNotEmpty()) mergedDetails[DETAIL_CATEGORY] = mergedCategories.joinToString(",")
                val mergedLost = comp.mapNotNull { it.details[DETAIL_LOST_TRAIT]?.takeIf(String::isNotBlank) }.distinct()
                if (mergedLost.isNotEmpty()) mergedDetails[DETAIL_LOST_TRAIT] = mergedLost.joinToString("；")
                if (comp.size > 1) mergedDetails[DETAIL_MERGED_OVERLAP] = "true"
                if (compPromoted.isNotEmpty()) {
                    mergedDetails[DETAIL_NOTES] = "whole_block_reformat"
                    val distinctBlocks = finalPatches.map { it.blockId }.distinct()
                    mergedDetails[DETAIL_GRANULARITY] = if (distinctBlocks.size > 1) "cross_block" else "block"
                }

                resolved.add(
                    CandidateGroup(
                        title = mergedTitle,
                        reason = mergedReason,
                        keptIn = mergedKeptIn,
                        isDelete = finalPatches.any { it.after.isEmpty() },
                        patches = finalPatches,
                        details = mergedDetails,
                    ),
                )
            }
        }

        // Step 4: Append standalone whole-part formatted blocks untouched by any group.
        for ((partNo, formattedText) in formattedBlocksByPart) {
            if (partNo in touchedParts) continue
            val spec = partByNo[partNo] ?: continue
            if (formattedText != spec.text) {
                resolved.add(
                    CandidateGroup(
                        title = spec.block.title,
                        reason = "",
                        keptIn = "",
                        isDelete = formattedText.isEmpty(),
                        patches = listOf(ForgePatch(spec.block.id, spec.start, spec.end, spec.text, formattedText)),
                        details = mapOf(DETAIL_GRANULARITY to "block"),
                    ),
                )
            }
        }

        return resolved
    }

    private fun groupsOverlap(a: CandidateGroup, b: CandidateGroup): Boolean {
        for (pa in a.patches) {
            for (pb in b.patches) {
                if (pa.blockId == pb.blockId && pa.start < pb.end && pb.start < pa.end) {
                    return true
                }
            }
        }
        return false
    }

    // ---- Lock Restoration & Verification ----

    private data class LockRestoreResult(
        val text: String,
        val violation: String? = null,
        val violatedMarkers: List<String> = emptyList(),
    )

    private fun isPartFullyLocked(spec: PartSpec, markIndex: MarkIndex): Boolean =
        spec.block.id in markIndex.wholeLockedBlockIds ||
            isRangeCoveredByMarks(spec.block.id, spec.start, spec.end, markIndex.lockRangesByBlock)

    private fun hasBoundaryCrossingLock(spec: PartSpec, markIndex: MarkIndex): Boolean {
        val locks = markIndex.lockRangesByBlock[spec.block.id].orEmpty()
        return locks.any { lock ->
            lock.start < spec.end &&
                spec.start < lock.end &&
                !(lock.start >= spec.start && lock.end <= spec.end)
        }
    }

    private fun normalizeLooseMarkers(text: String, word: String?): String {
        if (word.isNullOrEmpty()) return text
        return DistillLockMarkers.looseMarker(word).replace(text) { match ->
            DistillLockMarkers.marker(word, DistillLockMarkers.number(match))
        }
    }

    private fun restorePartLocks(
        raw: String,
        spec: PartSpec,
        lockIndex: LockIndex,
        markIndex: MarkIndex,
        warnings: MutableList<String>,
    ): LockRestoreResult {
        if (isPartFullyLocked(spec, markIndex)) {
            warnings.add("locked_part:${spec.part}")
            return LockRestoreResult(raw, violation = "locked_part")
        }
        if (hasBoundaryCrossingLock(spec, markIndex)) {
            warnings.add("lock_boundary_conflict:${spec.block.id}")
            return LockRestoreResult(raw, violation = "boundary_conflict")
        }

        val word = lockIndex.word
        if (word == null) {
            // No lock markers were issued; still verify any inline span locks inside this part remain verbatim.
            val inlineLocks = markIndex.lockRangesByBlock[spec.block.id].orEmpty()
                .filter { it.start >= spec.start && it.end <= spec.end }
            for (lock in inlineLocks) {
                val lockedText = spec.block.content.substring(lock.start, lock.end)
                if (lockedText.isNotEmpty() && !raw.contains(lockedText)) {
                    warnings.add("lock_missing:${spec.block.id}")
                    return LockRestoreResult(raw, violation = "missing")
                }
            }
            return LockRestoreResult(raw)
        }

        val canonical = normalizeLooseMarkers(raw, word)
        val exact = DistillLockMarkers.exactMarker(word)
        val foundNumbers = exact.findAll(canonical).map(DistillLockMarkers::number).toList()
        val counts = foundNumbers.groupingBy { it }.eachCount()

        val expectedEntries = lockIndex.entriesByPart[spec.part].orEmpty()
        val violated = ArrayList<String>()
        var violationKind: String? = null

        for (entry in expectedEntries) {
            when (counts[entry.number] ?: 0) {
                0 -> {
                    if (!wroteVerbatim(entry.text, canonical)) {
                        warnings.add("lock_missing:${entry.marker}")
                        violated.add(entry.marker)
                        violationKind = violationKind ?: "missing"
                    }
                }
                1 -> Unit
                else -> {
                    warnings.add("lock_repeated:${entry.marker}")
                    violated.add(entry.marker)
                    violationKind = violationKind ?: "repeated"
                }
            }
        }

        for (num in counts.keys) {
            val entry = lockIndex.markerByNumber[num]
            if (entry == null) {
                val unknownToken = DistillLockMarkers.marker(word, num)
                warnings.add("lock_unknown:$unknownToken")
                violated.add(unknownToken)
                violationKind = violationKind ?: "unknown"
            } else if (entry.part != spec.part) {
                warnings.add("lock_moved:${spec.block.id}:${entry.marker}")
                if ((counts[num] ?: 0) > 1) {
                    warnings.add("lock_repeated:${entry.marker}")
                }
                violated.add(entry.marker)
                violationKind = violationKind ?: "moved"
            }
        }

        // Single-pass replacement only for valid own single-use markers; restored text is never re-scanned.
        val restored = exact.replace(canonical) { match ->
            val num = DistillLockMarkers.number(match)
            val entry = lockIndex.markerByNumber[num]
            if (entry != null && entry.part == spec.part && counts[num] == 1) entry.text else match.value
        }

        return LockRestoreResult(
            text = restored,
            violation = violationKind,
            violatedMarkers = violated,
        )
    }

    private fun wroteVerbatim(lockedText: String, text: String): Boolean =
        lockedText.length >= MIN_VERBATIM_LOCK_CHARS && singleOccurrence(text, lockedText) != null

    // ---- Patch Application ----

    private fun applyBlockPatchesDescending(baseContent: String, rawPatches: List<ForgePatch>): String {
        val deduped = rawPatches.distinctBy { listOf(it.start, it.end, it.before, it.after) }
        val ordered = deduped.sortedWith(compareBy<ForgePatch>({ it.start }, { it.end }))
        var prevEnd = 0
        for (patch in ordered) {
            if (patch.start < 0 || patch.end < patch.start || patch.end > baseContent.length ||
                DistillEditing.snapSurrogateOffset(baseContent, patch.start) != patch.start ||
                DistillEditing.snapSurrogateOffset(baseContent, patch.end) != patch.end
            ) {
                throw ForgeFailure("invalid_patch_range", 400)
            }
            if (baseContent.substring(patch.start, patch.end) != patch.before) {
                throw ForgeFailure("patch_baseline_mismatch", 409)
            }
            if (patch.start < prevEnd) {
                throw ForgeFailure("overlapping_patches", 400)
            }
            prevEnd = patch.end
        }
        val sb = StringBuilder(baseContent)
        for (patch in ordered.asReversed()) {
            sb.replace(patch.start, patch.end, patch.after)
        }
        return sb.toString()
    }

    // ---- Markdown Heading Normalization & Visible Code-Point Counting ----

    private fun stripDuplicateOuterHeading(text: String, blockTitle: String, shortIndex: Int?): String {
        val expectedTitle = blockTitle.trim()
        if (expectedTitle.isEmpty() || text.isBlank()) return text

        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split('\n')
        val firstNonBlank = lines.indexOfFirst { it.isNotBlank() }
        if (firstNonBlank < 0) return text

        val line = lines[firstNonBlank].trim()
        val match = OUTER_HEADING_PREFIX_REGEX.matchEntire(line) ?: return text
        var extracted = (1..5).firstNotNullOfOrNull { idx ->
            match.groupValues[idx].takeIf { it.isNotEmpty() }
        }?.trim().orEmpty()
        extracted = unwrapHeadingDecorators(extracted.replace(ATX_HEADING_SUFFIX_REGEX, "").trim())
        val withoutPrefix = unwrapHeadingDecorators(
            HEADING_PART_PREFIX_REGEX.replaceFirst(extracted, "").trim(),
        )
        val matchesTitle = extracted == expectedTitle ||
            withoutPrefix == expectedTitle ||
            (shortIndex != null && extracted == "$shortIndex. $expectedTitle")

        if (!matchesTitle) return text

        var nextStart = firstNonBlank + 1
        while (nextStart < lines.size && lines[nextStart].isBlank()) {
            nextStart++
        }
        return lines.subList(nextStart, lines.size).joinToString("\n")
    }

    private fun unwrapHeadingDecorators(text: String): String {
        var current = text.trim()
        repeat(3) {
            val next = when {
                current.startsWith("**") && current.endsWith("**") && current.length > 4 ->
                    current.substring(2, current.length - 2).trim()
                current.startsWith("【") && current.endsWith("】") && current.length > 2 ->
                    current.substring(1, current.length - 1).trim()
                current.startsWith("[") && current.endsWith("]") && current.length > 2 ->
                    current.substring(1, current.length - 1).trim()
                current.startsWith("「") && current.endsWith("」") && current.length > 2 ->
                    current.substring(1, current.length - 1).trim()
                else -> return current
            }
            current = next
        }
        return current
    }

    /**
     * Count visible text characters inside a block body by Unicode code points:
     * skips all whitespace and real Markdown syntax markers while preserving actual prose punctuation.
     */
    private fun countVisibleCodePoints(markdown: String): Int {
        if (markdown.isEmpty()) return 0
        val normalized = markdown.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split('\n')
        var fenceChar: Char? = null
        var fenceLen = 0
        var prevNonBlank = false
        var total = 0

        for (rawLine in lines) {
            val fenceMatch = FENCE_OPEN_REGEX.find(rawLine)
            if (fenceChar != null) {
                if (fenceMatch != null) {
                    val run = fenceMatch.groupValues[1]
                    val trailing = rawLine.substring(fenceMatch.range.last + 1)
                    if (run[0] == fenceChar && run.length >= fenceLen && trailing.isBlank()) {
                        fenceChar = null
                        fenceLen = 0
                        prevNonBlank = false
                        continue
                    }
                }
                total += countNonWhitespaceCodePoints(rawLine)
                continue
            } else if (fenceMatch != null) {
                val run = fenceMatch.groupValues[1]
                fenceChar = run[0]
                fenceLen = run.length
                prevNonBlank = false
                continue
            }

            if (rawLine.isBlank()) {
                prevNonBlank = false
                continue
            }
            if (HR_LINE_REGEX.matches(rawLine) ||
                (prevNonBlank && SETEXT_H1_LINE_REGEX.matches(rawLine)) ||
                TABLE_SEPARATOR_REGEX.matches(rawLine) ||
                TABLE_SINGLE_COL_SEP_REGEX.matches(rawLine)
            ) {
                prevNonBlank = false
                continue
            }

            var line = rawLine
            while (BLOCKQUOTE_PREFIX_REGEX.containsMatchIn(line)) {
                line = BLOCKQUOTE_PREFIX_REGEX.replaceFirst(line, "")
            }
            if (ATX_HEADING_PREFIX_REGEX.containsMatchIn(line)) {
                line = ATX_HEADING_PREFIX_REGEX.replaceFirst(line, "")
                line = ATX_HEADING_SUFFIX_REGEX.replace(line, "")
            } else if (LIST_MARKER_PREFIX_REGEX.containsMatchIn(line)) {
                line = LIST_MARKER_PREFIX_REGEX.replaceFirst(line, "")
                line = TASK_CHECKBOX_PREFIX_REGEX.replaceFirst(line, "")
            }

            val trimmedLine = line.trim()
            val isTableRow = trimmedLine.length >= 2 && trimmedLine.startsWith("|") && trimmedLine.endsWith("|")
            total += countInlineVisibleCodePoints(if (isTableRow) trimmedLine else line, isTableRow)
            prevNonBlank = true
        }
        return total
    }

    private fun countInlineVisibleCodePoints(line: String, isTableRow: Boolean): Int {
        var extraCodeCount = 0
        // Protect inline code spans first so Markdown delimiters inside code are counted literally.
        var text = MD_INLINE_CODE_REGEX.replace(line) { m ->
            val inner = m.groupValues[2]
            extraCodeCount += countNonWhitespaceCodePoints(inner)
            CODE_SPAN_PLACEHOLDER.toString()
        }
        // Protect backslash-escaped Markdown punctuation as 1 visible literal code point.
        text = MD_ESCAPED_CHAR_REGEX.replace(text, ESCAPED_CHAR_PLACEHOLDER.toString())
        if (isTableRow) {
            text = text.substring(1, text.length - 1).replace("|", " ")
        }
        text = MD_IMAGE_REGEX.replace(text, "$1")
        text = MD_LINK_REGEX.replace(text, "$1")
        text = MD_AUTOLINK_REGEX.replace(text, "$1")
        repeat(4) {
            val prev = text
            text = MD_STRONG_EM_STAR_REGEX.replace(text, "$1")
            text = MD_STRONG_STAR_REGEX.replace(text, "$1")
            text = MD_EM_STAR_REGEX.replace(text, "$1")
            text = MD_STRONG_EM_UNDER_REGEX.replace(text, "$1")
            text = MD_STRONG_UNDER_REGEX.replace(text, "$1")
            text = MD_EM_UNDER_REGEX.replace(text, "$1")
            text = MD_STRIKE_REGEX.replace(text, "$1")
            if (text == prev) return@repeat
        }
        return extraCodeCount + countNonWhitespaceCodePoints(text)
    }

    private fun countNonWhitespaceCodePoints(text: String): Int {
        var count = 0
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            i += Character.charCount(cp)
            if (cp == CODE_SPAN_PLACEHOLDER.code ||
                Character.isWhitespace(cp) ||
                Character.isSpaceChar(cp) ||
                cp == 0xFEFF ||
                cp == 0x200B
            ) {
                continue
            }
            count++
        }
        return count
    }

    // ---- Small Utilities ----

    private fun unparseableOutput(rawText: String, warnings: List<String>): ForgeOutput {
        val trimmed = rawText.trim()
        val items = if (trimmed.isEmpty()) {
            emptyList()
        } else {
            listOf(
                ForgeItem(
                    id = "unassigned-1",
                    kind = ITEM_UNASSIGNED,
                    title = "",
                    proposal = trimmed,
                    details = mapOf("reason" to "unparseable"),
                ),
            )
        }
        return ForgeOutput(
            text = rawText,
            style = null,
            items = items,
            partial = true,
            warnings = warnings,
        )
    }

    private fun overlapsRanges(start: Int, end: Int, ranges: List<SpanRange>?): Boolean {
        if (ranges.isNullOrEmpty()) return false
        return ranges.any { start < it.end && it.start < end }
    }

    private fun isRangeCoveredByMarks(
        blockId: String,
        start: Int,
        end: Int,
        marksByBlock: Map<String, List<SpanRange>>,
    ): Boolean {
        val ranges = marksByBlock[blockId].orEmpty()
        return ranges.any { it.start <= start && it.end >= end }
    }

    private fun singleOccurrence(text: String, needle: String): Int? {
        if (needle.isEmpty()) return null
        val first = text.indexOf(needle)
        return first.takeIf { it >= 0 && text.indexOf(needle, it + 1) < 0 }
    }

    private fun strField(obj: JsonObject, vararg keys: String): String {
        for (key in keys) {
            val value = (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()
            if (!value.isNullOrEmpty()) return value
        }
        return ""
    }

    private fun intField(obj: JsonObject, vararg keys: String): Int? {
        for (key in keys) {
            val prim = obj[key] as? JsonPrimitive ?: continue
            val value = prim.intOrNull ?: prim.contentOrNull?.trim()?.toIntOrNull()
            if (value != null) return value
        }
        return null
    }

    private fun boolField(obj: JsonObject, vararg keys: String): Boolean? {
        for (key in keys) {
            val prim = obj[key] as? JsonPrimitive ?: continue
            val value = prim.booleanOrNull
            if (value != null) return value
        }
        return null
    }
}
