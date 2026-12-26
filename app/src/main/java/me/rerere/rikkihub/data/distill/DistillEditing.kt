package me.rerere.rikkihub.data.distill

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Minimal block projection used by the whole-document editor buffer and undo history. */
@Serializable
data class DistillEditableBlock(
    val blockId: String,
    val key: String? = null,
    val title: String,
    val content: String = "",
    val enabled: Boolean = true,
)

@Serializable
enum class DistillBoundaryDirection {
    /** Immediately before a structural newline: belongs to the end of the left block. */
    @SerialName("left")
    LEFT,

    /** Immediately after a structural newline: belongs to the start of the right block. */
    @SerialName("right")
    RIGHT,
}

@Serializable
data class DistillBlockSpan(
    val blockIndex: Int,
    val blockId: String,
    val key: String? = null,
    val title: String,
    val enabled: Boolean,
    val startOffset: Int,
    val endOffset: Int,
) {
    val length: Int get() = endOffset - startOffset

    fun containsPosition(offset: Int): Boolean = offset in startOffset..endOffset
}

/**
 * Metadata for the single plain `'\n'` projected between two adjacent blocks.
 * The newline occupies `[offset, offset + 1)` in the continuous buffer.
 * Position `offset` maps to the end of [leftBlockId]; `offset + 1` maps to the start of [rightBlockId].
 */
@Serializable
data class DistillStructuralBoundary(
    val boundaryIndex: Int,
    val offset: Int,
    val leftBlockId: String,
    val rightBlockId: String,
    val leftBlockIndex: Int,
    val rightBlockIndex: Int,
)

/** Cursor endpoint anchored to a block ID and UTF-16 offset within that block's content. */
@Serializable
data class DistillBlockAnchor(
    val blockId: String,
    val offset: Int,
    val boundaryDirection: DistillBoundaryDirection? = null,
)

/** Directed selection preserved across view switches, rotation, IME toggles, and undo/redo. */
@Serializable
data class DistillBlockSelection(
    val anchor: DistillBlockAnchor,
    val focus: DistillBlockAnchor,
) {
    val isCollapsed: Boolean
        get() = anchor.blockId == focus.blockId && anchor.offset == focus.offset
}

/** Directed UTF-16 selection inside a continuous buffer (`anchor` may be > `focus`). */
@Serializable
data class DistillBufferSelection(
    val anchor: Int,
    val focus: Int,
) {
    val min: Int get() = minOf(anchor, focus)
    val max: Int get() = maxOf(anchor, focus)
    val isCollapsed: Boolean get() = anchor == focus
    val isBackward: Boolean get() = anchor > focus

    companion object {
        fun collapsed(offset: Int): DistillBufferSelection = DistillBufferSelection(offset, offset)
    }
}

enum class DistillDeleteDirection {
    BACKWARD,
    FORWARD,
    REPLACE,
}

/** Single UTF-16 range replacement `[start, end)` -> [insertedLength] code units (ProseMirror StepMap style). */
@Serializable
data class DistillTextChange(
    val start: Int,
    val end: Int,
    val insertedLength: Int,
) {
    val deletedLength: Int get() = (end - start).coerceAtLeast(0)
    val delta: Int get() = insertedLength - deletedLength
}

data class DistillBufferEditDiff(
    val replaceStart: Int,
    val replaceEnd: Int,
    val insertedText: String,
    val deleteDirection: DistillDeleteDirection,
)

data class DistillWholeEditResult(
    val document: DistillWholeDocument,
    val selection: DistillBufferSelection,
    val blockSelection: DistillBlockSelection?,
    val composing: DistillTextRange? = null,
    val blocksChanged: Boolean = false,
    val changedBlockIds: Set<String> = emptySet(),
    val structuralBoundaryBlocked: Boolean = false,
)

/**
 * Pure whole-document projection backed strictly by an ordered list of blocks.
 *
 * Every pair of adjacent blocks is separated in [text] by a single plain `'\n'` tracked explicitly
 * in [boundaries]. No private-use sentinel characters are ever inserted into the text, and content
 * newlines or headings inside a block never split or merge blocks.
 *
 * Invariant: the closed intervals `[span.startOffset, span.endOffset]` partition `{0..text.length}`
 * into pairwise-disjoint sets, so every UTF-16 cursor position maps unambiguously to exactly one
 * block and local offset (including N consecutive empty blocks with N-1 structural newlines and N
 * distinct cursor offsets).
 */
class DistillWholeDocument private constructor(
    val blocks: List<DistillEditableBlock>,
    val text: String,
    val spans: List<DistillBlockSpan>,
    val boundaries: List<DistillStructuralBoundary>,
) {
    private val spanByBlockId: Map<String, DistillBlockSpan> = spans.associateBy { it.blockId }
    private val boundaryByOffset: Map<Int, DistillStructuralBoundary> = boundaries.associateBy { it.offset }

    fun spanOf(blockId: String): DistillBlockSpan? = spanByBlockId[blockId]

    fun boundaryAtOffset(offset: Int): DistillStructuralBoundary? = boundaryByOffset[offset]

    /**
     * Resolve a UTF-16 buffer position to its owning block and block-local offset.
     * Positions immediately before a structural newline belong to the left block's end;
     * positions immediately after belong to the right block's start.
     */
    fun positionAt(bufferOffset: Int): DistillBlockAnchor? {
        if (spans.isEmpty()) return null
        val clamped = bufferOffset.coerceIn(0, text.length)
        val span = findSpanForOffset(clamped) ?: return null
        val localRaw = (clamped - span.startOffset).coerceIn(0, span.length)
        val local = snapSurrogateOffset(blocks[span.blockIndex].content, localRaw, biasForward = false)
        val direction = when {
            clamped == span.endOffset && span.blockIndex < boundaries.size -> DistillBoundaryDirection.LEFT
            clamped == span.startOffset && span.blockIndex > 0 -> DistillBoundaryDirection.RIGHT
            else -> null
        }
        return DistillBlockAnchor(
            blockId = span.blockId,
            offset = local,
            boundaryDirection = direction,
        )
    }

    /** Convert a block-local anchor back to its exact buffer UTF-16 offset. */
    fun bufferOffsetOf(anchor: DistillBlockAnchor): Int? {
        val span = spanByBlockId[anchor.blockId] ?: return null
        val content = blocks[span.blockIndex].content
        val local = snapSurrogateOffset(content, anchor.offset, biasForward = false)
        return span.startOffset + local
    }

    /** Convert a directed buffer selection into a block-anchored directed selection. */
    fun toBlockSelection(selection: DistillBufferSelection): DistillBlockSelection? {
        val anchor = positionAt(selection.anchor) ?: return null
        val focus = positionAt(selection.focus) ?: return null
        return DistillBlockSelection(anchor = anchor, focus = focus)
    }

    /** Convert a block-anchored directed selection back into buffer coordinates. */
    fun toBufferSelection(selection: DistillBlockSelection): DistillBufferSelection? {
        val anchorOffset = bufferOffsetOf(selection.anchor) ?: return null
        val focusOffset = bufferOffsetOf(selection.focus) ?: return null
        return DistillBufferSelection(anchor = anchorOffset, focus = focusOffset)
    }

    /**
     * Extract plain clipboard text for a buffer selection.
     * Contains only the user's original characters and ordinary `'\n'` characters—never sentinel
     * markers or rendered output formatting.
     */
    fun extractClipboardText(selection: DistillBufferSelection): String {
        if (text.isEmpty() || selection.isCollapsed) return ""
        val start = snapSurrogateOffset(text, selection.min, biasForward = false)
        val end = snapSurrogateOffset(text, selection.max, biasForward = true)
        return if (start < end) text.substring(start, end) else ""
    }

    /**
     * Apply an explicit UTF-16 replacement `[replaceStart, replaceEnd)` -> [insertedText] to this
     * whole-document buffer, enforcing block identity and structural newline rules:
     *
     * 1. Intra-block edit: edits only the owning block; embedded newlines/headings/separators stay
     *    literal content and never split blocks.
     * 2. Backspace touching only a structural newline: preserves both blocks and moves cursor to
     *    the end of the left block.
     * 3. Forward-delete touching only a structural newline: preserves both blocks and moves cursor
     *    to the start of the right block.
     * 4. Cross-boundary replacement/deletion: trims each block's selected portion, inserts
     *    [insertedText] into the document-order starting block, keeps trailing text and empty block
     *    identities intact, and rebuilds all structural newlines.
     */
    fun applyChange(
        replaceStart: Int,
        replaceEnd: Int,
        insertedText: String,
        deleteDirection: DistillDeleteDirection = DistillDeleteDirection.REPLACE,
        composing: DistillTextRange? = null,
    ): DistillWholeEditResult {
        if (spans.isEmpty()) {
            return DistillWholeEditResult(
                document = this,
                selection = DistillBufferSelection.collapsed(0),
                blockSelection = null,
                composing = null,
                blocksChanged = false,
            )
        }

        val rawStart = replaceStart.coerceIn(0, text.length)
        val rawEnd = replaceEnd.coerceIn(rawStart, text.length)
        val start = snapSurrogateOffset(text, rawStart, biasForward = false)
        val end = snapSurrogateOffset(text, rawEnd, biasForward = true)

        // Structural single-boundary delete checks (backspace / forward-delete without replacement).
        if (insertedText.isEmpty() && end == start + 1) {
            val boundary = boundaryByOffset[start]
            if (boundary != null) {
                if (deleteDirection == DistillDeleteDirection.BACKWARD) {
                    val leftEnd = spans[boundary.leftBlockIndex].endOffset
                    val sel = DistillBufferSelection.collapsed(leftEnd)
                    return DistillWholeEditResult(
                        document = this,
                        selection = sel,
                        blockSelection = toBlockSelection(sel),
                        composing = null,
                        blocksChanged = false,
                        structuralBoundaryBlocked = true,
                    )
                }
                if (deleteDirection == DistillDeleteDirection.FORWARD) {
                    val rightStart = spans[boundary.rightBlockIndex].startOffset
                    val sel = DistillBufferSelection.collapsed(rightStart)
                    return DistillWholeEditResult(
                        document = this,
                        selection = sel,
                        blockSelection = toBlockSelection(sel),
                        composing = null,
                        blocksChanged = false,
                        structuralBoundaryBlocked = true,
                    )
                }
            }
        }

        val startSpan = findSpanForOffset(start)!!
        val endSpan = findSpanForOffset(end)!!

        // Case 1: Pure intra-block edit.
        if (startSpan.blockIndex == endSpan.blockIndex) {
            val block = blocks[startSpan.blockIndex]
            val localStart = (start - startSpan.startOffset).coerceIn(0, block.content.length)
            val localEnd = (end - startSpan.startOffset).coerceIn(localStart, block.content.length)
            val newContent = buildString(block.content.length - (localEnd - localStart) + insertedText.length) {
                append(block.content, 0, localStart)
                append(insertedText)
                append(block.content, localEnd, block.content.length)
            }
            val changed = newContent != block.content
            val nextBlocks = if (!changed) {
                blocks
            } else {
                blocks.toMutableList().apply {
                    set(startSpan.blockIndex, block.copy(content = newContent))
                }
            }
            val nextDoc = if (!changed) this else fromBlocks(nextBlocks)
            val nextSpan = nextDoc.spans[startSpan.blockIndex]
            val cursorLocal = snapSurrogateOffset(newContent, localStart + insertedText.length, biasForward = true)
            val nextCursor = nextSpan.startOffset + cursorLocal
            val nextSelection = DistillBufferSelection.collapsed(nextCursor)
            val mappedComposing = clampComposingToSpan(composing, nextSpan, nextDoc.text)
            return DistillWholeEditResult(
                document = nextDoc,
                selection = nextSelection,
                blockSelection = nextDoc.toBlockSelection(nextSelection),
                composing = mappedComposing,
                blocksChanged = changed,
                changedBlockIds = if (changed) setOf(block.blockId) else emptySet(),
            )
        }

        // Case 4: Cross-boundary deletion or replacement.
        val nextBlocks = ArrayList<DistillEditableBlock>(blocks.size)
        val changedIds = LinkedHashSet<String>()
        var targetLocalCursor = 0

        for (i in blocks.indices) {
            val block = blocks[i]
            val span = spans[i]
            if (i < startSpan.blockIndex || i > endSpan.blockIndex) {
                nextBlocks.add(block)
                continue
            }
            val overlapStart = maxOf(start, span.startOffset)
            val overlapEnd = minOf(end, span.endOffset)
            val cutStart = (overlapStart - span.startOffset).coerceIn(0, block.content.length)
            val cutEnd = (overlapEnd - span.startOffset).coerceIn(cutStart, block.content.length)

            val newContent = if (i == startSpan.blockIndex) {
                val insertAt = (start - span.startOffset).coerceIn(0, block.content.length)
                targetLocalCursor = insertAt + insertedText.length
                buildString(block.content.length - (cutEnd - cutStart) + insertedText.length) {
                    append(block.content, 0, insertAt)
                    append(insertedText)
                    append(block.content, maxOf(insertAt, cutEnd), block.content.length)
                }
            } else if (cutStart < cutEnd) {
                buildString(block.content.length - (cutEnd - cutStart)) {
                    append(block.content, 0, cutStart)
                    append(block.content, cutEnd, block.content.length)
                }
            } else {
                block.content
            }

            if (newContent != block.content) {
                changedIds.add(block.blockId)
                nextBlocks.add(block.copy(content = newContent))
            } else {
                nextBlocks.add(block)
            }
        }

        val nextDoc = if (changedIds.isEmpty()) this else fromBlocks(nextBlocks)
        val nextStartSpan = nextDoc.spans[startSpan.blockIndex]
        val clampedLocal = snapSurrogateOffset(
            nextDoc.blocks[startSpan.blockIndex].content,
            targetLocalCursor,
            biasForward = true,
        )
        val nextCursor = nextStartSpan.startOffset + clampedLocal
        val nextSelection = DistillBufferSelection.collapsed(nextCursor)
        val mappedComposing = clampComposingToSpan(composing, nextStartSpan, nextDoc.text)
        return DistillWholeEditResult(
            document = nextDoc,
            selection = nextSelection,
            blockSelection = nextDoc.toBlockSelection(nextSelection),
            composing = mappedComposing,
            blocksChanged = changedIds.isNotEmpty(),
            changedBlockIds = changedIds,
        )
    }

    /**
     * Convenience entry point for Compose `BasicTextField` (`TextFieldValue` before/after) that
     * infers the exact edit interval from selection and composing anchors rather than scanning for
     * newlines.
     */
    fun applyTextFieldUpdate(
        oldSelection: DistillBufferSelection,
        oldComposing: DistillTextRange?,
        newText: String,
        newSelection: DistillBufferSelection,
        newComposing: DistillTextRange?,
    ): DistillWholeEditResult {
        val diff = DistillEditing.inferBufferEditDiff(
            oldText = text,
            oldSelection = oldSelection,
            oldComposing = oldComposing,
            newText = newText,
            newSelection = newSelection,
            newComposing = newComposing,
        )
        if (diff == null) {
            val clampedSel = DistillBufferSelection(
                anchor = snapSurrogateOffset(text, newSelection.anchor, biasForward = false),
                focus = snapSurrogateOffset(text, newSelection.focus, biasForward = false),
            )
            val composingSpan = newComposing?.let { findSpanForOffset(it.min.coerceIn(0, text.length)) }
            return DistillWholeEditResult(
                document = this,
                selection = clampedSel,
                blockSelection = toBlockSelection(clampedSel),
                composing = if (composingSpan != null) clampComposingToSpan(newComposing, composingSpan, text) else null,
                blocksChanged = false,
            )
        }
        return applyChange(
            replaceStart = diff.replaceStart,
            replaceEnd = diff.replaceEnd,
            insertedText = diff.insertedText,
            deleteDirection = diff.deleteDirection,
            composing = newComposing,
        )
    }

    private fun findSpanForOffset(offset: Int): DistillBlockSpan? {
        var low = 0
        var high = spans.lastIndex
        while (low <= high) {
            val mid = (low + high) ushr 1
            val span = spans[mid]
            when {
                offset < span.startOffset -> high = mid - 1
                offset > span.endOffset -> low = mid + 1
                else -> return span
            }
        }
        return spans.lastOrNull()
    }

    private fun clampComposingToSpan(
        composing: DistillTextRange?,
        span: DistillBlockSpan,
        bufferText: String,
    ): DistillTextRange? {
        if (composing == null || composing.isEmpty) return null
        val norm = composing.normalized()
        val start = snapSurrogateOffset(
            bufferText,
            norm.start.coerceIn(span.startOffset, span.endOffset),
            biasForward = false,
        )
        val end = snapSurrogateOffset(
            bufferText,
            norm.end.coerceIn(start, span.endOffset),
            biasForward = true,
        )
        return if (start < end) DistillTextRange(start, end) else null
    }

    companion object {
        fun fromBlocks(blocks: List<DistillEditableBlock>): DistillWholeDocument {
            if (blocks.isEmpty()) {
                return DistillWholeDocument(
                    blocks = emptyList(),
                    text = "",
                    spans = emptyList(),
                    boundaries = emptyList(),
                )
            }
            val totalLen = blocks.sumOf { it.content.length } + (blocks.size - 1)
            val builder = StringBuilder(totalLen)
            val spans = ArrayList<DistillBlockSpan>(blocks.size)
            val boundaries = ArrayList<DistillStructuralBoundary>((blocks.size - 1).coerceAtLeast(0))

            for (i in blocks.indices) {
                val block = blocks[i]
                if (i > 0) {
                    val boundaryOffset = builder.length
                    builder.append('\n')
                    boundaries.add(
                        DistillStructuralBoundary(
                            boundaryIndex = i - 1,
                            offset = boundaryOffset,
                            leftBlockId = blocks[i - 1].blockId,
                            rightBlockId = block.blockId,
                            leftBlockIndex = i - 1,
                            rightBlockIndex = i,
                        )
                    )
                }
                val start = builder.length
                builder.append(block.content)
                val end = builder.length
                spans.add(
                    DistillBlockSpan(
                        blockIndex = i,
                        blockId = block.blockId,
                        key = block.key,
                        title = block.title,
                        enabled = block.enabled,
                        startOffset = start,
                        endOffset = end,
                    )
                )
            }
            return DistillWholeDocument(
                blocks = blocks.toList(),
                text = builder.toString(),
                spans = spans,
                boundaries = boundaries,
            )
        }

        fun fromDistillBlocks(blocks: List<DistillBlock>): DistillWholeDocument =
            fromBlocks(blocks.map { it.toEditableBlock() })
    }
}

/** Pure UTF-16 offset mapping, surrogate snapping, and selection-anchored edit diff utilities. */
object DistillEditing {
    /**
     * Snap [offset] so it never lands between a UTF-16 high surrogate and low surrogate.
     */
    fun snapSurrogateOffset(text: CharSequence, offset: Int, biasForward: Boolean = false): Int {
        val clamped = offset.coerceIn(0, text.length)
        if (clamped in 1 until text.length &&
            text[clamped - 1].isHighSurrogate() &&
            text[clamped].isLowSurrogate()
        ) {
            return if (biasForward) clamped + 1 else clamped - 1
        }
        return clamped
    }

    /**
     * Map a single UTF-16 position through [change] using ProseMirror StepMap semantics.
     * [assoc] `< 0` associates with content before an insertion/deletion; `>= 0` associates after.
     */
    fun mapOffset(offset: Int, change: DistillTextChange, assoc: Int = 1): Int {
        val oldEnd = change.end
        val newEnd = change.start + change.insertedLength
        return when {
            offset < change.start -> offset
            offset > oldEnd -> offset + change.delta
            offset == change.start && offset == oldEnd ->
                if (assoc < 0) change.start else newEnd
            offset == change.start -> change.start
            offset == oldEnd -> newEnd
            else -> if (assoc < 0) change.start else newEnd
        }
    }

    /**
     * Map a half-open UTF-16 range `[start, end)` through [change] without literal text search.
     * Insertions strictly before or at `start` shift the selection right; insertions strictly after
     * or at `end` leave `end` untouched; edits inside expand/contract the range.
     */
    fun mapRange(
        range: DistillTextRange,
        change: DistillTextChange,
        newText: CharSequence? = null,
    ): DistillTextRange {
        val norm = range.normalized()
        if (norm.isEmpty) {
            val mapped = mapOffset(norm.start, change, assoc = 1)
            val snapped = if (newText != null) snapSurrogateOffset(newText, mapped, biasForward = true) else mapped
            return DistillTextRange(snapped, snapped)
        }
        val mappedStart = mapOffset(norm.start, change, assoc = 1)
        val mappedEnd = mapOffset(norm.end, change, assoc = -1)
        val start = minOf(mappedStart, mappedEnd).coerceAtLeast(0)
        val end = maxOf(mappedStart, mappedEnd).coerceAtLeast(start)
        if (newText == null) return DistillTextRange(start, end)
        val snappedStart = snapSurrogateOffset(newText, start, biasForward = false)
        val snappedEnd = snapSurrogateOffset(newText, end, biasForward = true).coerceAtLeast(snappedStart)
        return DistillTextRange(snappedStart, snappedEnd)
    }

    /** Map a [DistillTextSelection] across a source edit and update its [newSourceVersion]. */
    fun mapSelection(
        selection: DistillTextSelection,
        change: DistillTextChange,
        newSourceVersion: Long,
        newText: CharSequence? = null,
    ): DistillTextSelection {
        val mapped = mapRange(
            range = DistillTextRange(selection.startOffset, selection.endOffset),
            change = change,
            newText = newText,
        )
        return selection.copy(
            sourceVersion = newSourceVersion,
            startOffset = mapped.start,
            endOffset = mapped.end,
        )
    }

    /**
     * Infer the exact UTF-16 edit interval between [oldText] and [newText] using cursor/selection
     * and IME composing anchors so edits on repeated text or consecutive structural newlines
     * always identify the true modified offset.
     */
    fun inferBufferEditDiff(
        oldText: String,
        oldSelection: DistillBufferSelection,
        oldComposing: DistillTextRange?,
        newText: String,
        newSelection: DistillBufferSelection,
        newComposing: DistillTextRange?,
    ): DistillBufferEditDiff? {
        if (oldText == newText) return null

        val oldSelMin = oldSelection.min.coerceIn(0, oldText.length)
        val oldSelMax = oldSelection.max.coerceIn(oldSelMin, oldText.length)
        val newSelMin = newSelection.min.coerceIn(0, newText.length)
        val newSelMax = newSelection.max.coerceIn(newSelMin, newText.length)

        // Fast exact paths anchored by selection (safe even while IME composing is active,
        // because they verify the rest of the string outside the single edited span is identical).
        if (oldSelection.isCollapsed && newSelection.isCollapsed) {
            val p = oldSelMin
            val q = newSelMin
            // Exact Backspace: deleted [q, p)
            if (q < p && oldText.length - newText.length == p - q &&
                oldText.regionMatches(0, newText, 0, q) &&
                oldText.regionMatches(p, newText, q, oldText.length - p)
            ) {
                return DistillBufferEditDiff(
                    replaceStart = q,
                    replaceEnd = p,
                    insertedText = "",
                    deleteDirection = DistillDeleteDirection.BACKWARD,
                )
            }
            // Exact Forward-Delete: deleted [p, p + deletedLen)
            if (q == p && newText.length < oldText.length) {
                val deletedLen = oldText.length - newText.length
                if (oldText.regionMatches(0, newText, 0, p) &&
                    oldText.regionMatches(p + deletedLen, newText, p, newText.length - p)
                ) {
                    return DistillBufferEditDiff(
                        replaceStart = p,
                        replaceEnd = p + deletedLen,
                        insertedText = "",
                        deleteDirection = DistillDeleteDirection.FORWARD,
                    )
                }
            }
            // Exact Insertion at p: inserted [p, q)
            if (q > p && newText.length - oldText.length == q - p &&
                oldText.regionMatches(0, newText, 0, p) &&
                oldText.regionMatches(p, newText, q, oldText.length - p)
            ) {
                return DistillBufferEditDiff(
                    replaceStart = p,
                    replaceEnd = p,
                    insertedText = newText.substring(p, q),
                    deleteDirection = DistillDeleteDirection.REPLACE,
                )
            }
        } else if (!oldSelection.isCollapsed && newSelection.isCollapsed && newSelMin >= oldSelMin) {
            // Exact selection replacement: replaced [oldSelMin, oldSelMax) with [oldSelMin, newSelMin)
            val suffixLen = oldText.length - oldSelMax
            if (newText.length - newSelMin == suffixLen &&
                oldText.regionMatches(0, newText, 0, oldSelMin) &&
                oldText.regionMatches(oldSelMax, newText, newSelMin, suffixLen)
            ) {
                return DistillBufferEditDiff(
                    replaceStart = oldSelMin,
                    replaceEnd = oldSelMax,
                    insertedText = newText.substring(oldSelMin, newSelMin),
                    deleteDirection = DistillDeleteDirection.REPLACE,
                )
            }
        }

        // General anchored diff (IME composing commits, autocorrect, multi-char replacements).
        val oldCompMin = oldComposing?.min?.coerceIn(0, oldText.length) ?: oldSelMin
        val oldCompMax = oldComposing?.max?.coerceIn(oldCompMin, oldText.length) ?: oldSelMax
        val newCompMin = newComposing?.min?.coerceIn(0, newText.length) ?: newSelMin
        val newCompMax = newComposing?.max?.coerceIn(newCompMin, newText.length) ?: newSelMax

        val prefixBound = minOf(oldText.length, newText.length, oldSelMin, newSelMin, oldCompMin, newCompMin)
        var prefix = 0
        while (prefix < prefixBound && oldText[prefix] == newText[prefix]) {
            prefix++
        }

        val maxSuffixByLength = minOf(oldText.length - prefix, newText.length - prefix)
        val suffixBound = minOf(
            maxSuffixByLength,
            (oldText.length - maxOf(oldSelMax, oldCompMax)).coerceAtLeast(0),
            (newText.length - maxOf(newSelMax, newCompMax)).coerceAtLeast(0),
        )
        var suffix = 0
        while (suffix < suffixBound &&
            oldText[oldText.length - 1 - suffix] == newText[newText.length - 1 - suffix]
        ) {
            suffix++
        }

        val replaceStart = prefix
        val replaceEnd = oldText.length - suffix
        val insertedEnd = newText.length - suffix
        val insertedText = if (insertedEnd > prefix) newText.substring(prefix, insertedEnd) else ""

        val direction = when {
            insertedText.isNotEmpty() || !oldSelection.isCollapsed -> DistillDeleteDirection.REPLACE
            newSelMin < oldSelMin -> DistillDeleteDirection.BACKWARD
            newSelMin == oldSelMin && replaceEnd > replaceStart -> DistillDeleteDirection.FORWARD
            else -> DistillDeleteDirection.REPLACE
        }
        return DistillBufferEditDiff(
            replaceStart = replaceStart,
            replaceEnd = replaceEnd,
            insertedText = insertedText,
            deleteDirection = direction,
        )
    }

    /** Extract the exact selected substring for a [DistillTextSelection] from [sourceText]. */
    fun sliceSourceText(sourceText: String, selection: DistillTextSelection): String {
        val start = snapSurrogateOffset(sourceText, selection.minOffset, biasForward = false)
        val end = snapSurrogateOffset(sourceText, selection.maxOffset, biasForward = true)
        return if (start < end) sourceText.substring(start, end) else ""
    }
}

private fun snapSurrogateOffset(text: CharSequence, offset: Int, biasForward: Boolean): Int =
    DistillEditing.snapSurrogateOffset(text, offset, biasForward)

// ---- Grouped Undo / Redo History ----

@Serializable
data class DistillUndoEntry(
    val beforeOrder: List<String>,
    val afterOrder: List<String>,
    val affectedBefore: List<DistillEditableBlock>,
    val affectedAfter: List<DistillEditableBlock>,
    val selectionBefore: DistillBlockSelection? = null,
    val selectionAfter: DistillBlockSelection? = null,
    val groupKey: String? = null,
    val timestampMs: Long = 0L,
)

@Serializable
data class DistillEditHistorySnapshot(
    val undoStack: List<DistillUndoEntry> = emptyList(),
    val redoStack: List<DistillUndoEntry> = emptyList(),
)

data class DistillUndoStepResult(
    val blocks: List<DistillEditableBlock>,
    val selection: DistillBlockSelection?,
    val canUndo: Boolean,
    val canRedo: Boolean,
)

/**
 * Grouped undo/redo history capturing affected blocks, block order, directed selection, and
 * block-local offsets on both ends (including consecutive empty blocks).
 */
class DistillEditHistory(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val coalesceWindowMs: Long = DEFAULT_COALESCE_WINDOW_MS,
) {
    private val undoStack = ArrayDeque<DistillUndoEntry>()
    private val redoStack = ArrayDeque<DistillUndoEntry>()

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()
    val undoCount: Int get() = undoStack.size
    val redoCount: Int get() = redoStack.size

    fun clear() {
        undoStack.clear()
        redoStack.clear()
    }

    fun record(
        beforeBlocks: List<DistillEditableBlock>,
        afterBlocks: List<DistillEditableBlock>,
        selectionBefore: DistillBlockSelection?,
        selectionAfter: DistillBlockSelection?,
        groupKey: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (beforeBlocks == afterBlocks) return false

        val beforeOrder = beforeBlocks.map { it.blockId }
        val afterOrder = afterBlocks.map { it.blockId }
        val beforeById = beforeBlocks.associateBy { it.blockId }
        val afterById = afterBlocks.associateBy { it.blockId }

        val affectedBefore = ArrayList<DistillEditableBlock>()
        val affectedAfter = ArrayList<DistillEditableBlock>()
        val allIds = LinkedHashSet<String>(beforeOrder.size + afterOrder.size).apply {
            addAll(beforeOrder)
            addAll(afterOrder)
        }
        for (id in allIds) {
            val prev = beforeById[id]
            val next = afterById[id]
            if (prev != next) {
                if (prev != null) affectedBefore.add(prev)
                if (next != null) affectedAfter.add(next)
            }
        }

        redoStack.clear()

        val previousTop = undoStack.lastOrNull()
        val canCoalesce = groupKey != null &&
            previousTop != null &&
            previousTop.groupKey == groupKey &&
            nowMs - previousTop.timestampMs <= coalesceWindowMs &&
            previousTop.beforeOrder == previousTop.afterOrder &&
            beforeOrder == afterOrder &&
            previousTop.affectedBefore.size == 1 &&
            previousTop.affectedAfter.size == 1 &&
            affectedBefore.size == 1 &&
            affectedAfter.size == 1 &&
            previousTop.affectedAfter[0].blockId == affectedAfter[0].blockId

        if (canCoalesce && previousTop != null) {
            undoStack.removeLast()
            undoStack.addLast(
                previousTop.copy(
                    affectedAfter = affectedAfter,
                    selectionAfter = selectionAfter,
                    timestampMs = nowMs,
                )
            )
            return true
        }

        if (undoStack.size >= maxEntries) {
            undoStack.removeFirst()
        }
        undoStack.addLast(
            DistillUndoEntry(
                beforeOrder = beforeOrder,
                afterOrder = afterOrder,
                affectedBefore = affectedBefore,
                affectedAfter = affectedAfter,
                selectionBefore = selectionBefore,
                selectionAfter = selectionAfter,
                groupKey = groupKey,
                timestampMs = nowMs,
            )
        )
        return true
    }

    fun undo(currentBlocks: List<DistillEditableBlock>): DistillUndoStepResult? {
        val entry = undoStack.removeLastOrNull() ?: return null
        redoStack.addLast(entry)
        val restored = applyTransition(
            currentBlocks = currentBlocks,
            targetOrder = entry.beforeOrder,
            sourceOrder = entry.afterOrder,
            restoreBlocks = entry.affectedBefore,
            replacedBlocks = entry.affectedAfter,
        )
        return DistillUndoStepResult(
            blocks = restored,
            selection = entry.selectionBefore,
            canUndo = canUndo,
            canRedo = canRedo,
        )
    }

    fun redo(currentBlocks: List<DistillEditableBlock>): DistillUndoStepResult? {
        val entry = redoStack.removeLastOrNull() ?: return null
        undoStack.addLast(entry)
        val restored = applyTransition(
            currentBlocks = currentBlocks,
            targetOrder = entry.afterOrder,
            sourceOrder = entry.beforeOrder,
            restoreBlocks = entry.affectedAfter,
            replacedBlocks = entry.affectedBefore,
        )
        return DistillUndoStepResult(
            blocks = restored,
            selection = entry.selectionAfter,
            canUndo = canUndo,
            canRedo = canRedo,
        )
    }

    fun exportSnapshot(): DistillEditHistorySnapshot = DistillEditHistorySnapshot(
        undoStack = undoStack.toList(),
        redoStack = redoStack.toList(),
    )

    companion object {
        const val DEFAULT_MAX_ENTRIES = 200
        const val DEFAULT_COALESCE_WINDOW_MS = 800L

        fun fromSnapshot(
            snapshot: DistillEditHistorySnapshot,
            maxEntries: Int = DEFAULT_MAX_ENTRIES,
            coalesceWindowMs: Long = DEFAULT_COALESCE_WINDOW_MS,
        ): DistillEditHistory = DistillEditHistory(maxEntries, coalesceWindowMs).apply {
            undoStack.addAll(snapshot.undoStack.takeLast(maxEntries))
            redoStack.addAll(snapshot.redoStack.takeLast(maxEntries))
        }

        private fun applyTransition(
            currentBlocks: List<DistillEditableBlock>,
            targetOrder: List<String>,
            sourceOrder: List<String>,
            restoreBlocks: List<DistillEditableBlock>,
            replacedBlocks: List<DistillEditableBlock>,
        ): List<DistillEditableBlock> {
            val currentById = currentBlocks.associateByTo(LinkedHashMap()) { it.blockId }
            val restoreById = restoreBlocks.associateBy { it.blockId }
            val replacedIds = replacedBlocks.mapTo(HashSet()) { it.blockId }

            // Remove blocks that were created by the reverted transition and restore modified/deleted ones.
            for (id in replacedIds) {
                if (id !in restoreById) {
                    currentById.remove(id)
                }
            }
            for ((id, block) in restoreById) {
                currentById[id] = block
            }

            // If the transition did not change block order, preserve current live order (including
            // any unrelated blocks merged from another device) while restoring affected items in place.
            if (targetOrder == sourceOrder) {
                val result = ArrayList<DistillEditableBlock>(currentById.size)
                val seen = HashSet<String>(currentById.size)
                for (block in currentBlocks) {
                    val live = currentById[block.blockId] ?: continue
                    if (seen.add(live.blockId)) result.add(live)
                }
                for (id in targetOrder) {
                    val live = currentById[id] ?: continue
                    if (seen.add(live.blockId)) result.add(live)
                }
                return result
            }

            // Otherwise restore recorded order and append any externally added blocks.
            val result = ArrayList<DistillEditableBlock>(currentById.size)
            val seen = HashSet<String>(currentById.size)
            for (id in targetOrder) {
                val live = currentById[id] ?: continue
                if (seen.add(id)) result.add(live)
            }
            for ((id, block) in currentById) {
                if (seen.add(id)) result.add(block)
            }
            return result
        }
    }
}
