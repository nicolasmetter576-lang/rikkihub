package me.rerere.rikkihub.ui.pages.extensions.workspace

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.withFrameNanos
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import kotlin.concurrent.Volatile
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import me.rerere.rikkihub.ui.theme.composerSurface
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import kotlin.math.abs
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.theme.JetbrainsMono
import me.rerere.rikkihub.ui.theme.LocalReadingColors
import me.rerere.rikkihub.ui.theme.ReadingScene
import me.rerere.rikkihub.ui.theme.ReadingSurface
import me.rerere.rikkihub.ui.theme.readableOn
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.IntSize

/** Key of the 推敲 entry in a text selection menu. */
internal object TuiqiaoMenuKey

private object QuoteMenuKey

@Composable
internal fun Modifier.workspaceQuote(state: TextFieldState, onQuote: ((String) -> Unit)?): Modifier {
    if (onQuote == null) return this
    val label = stringResource(R.string.workspace_editor_quote_chat)
    val recipient by rememberUpdatedState(onQuote)
    return appendTextContextMenuComponents {
        val range = state.selection
        if (!range.collapsed) {
            val selected = state.text.substring(range.min, range.max)
            item(key = QuoteMenuKey, label = label) {
                if (recipient === onQuote && state.selection == range && state.text.substring(range.min, range.max) == selected) {
                    onQuote(selected)
                }
                close()
            }
        }
    }
}

/** Key of the 再造 entry in a text selection menu. */
internal object ZaizaoMenuKey

private object TranslateMenuKey

internal fun isWorkspaceMarkdownFile(fileName: String): Boolean =
    fileName.substringAfterLast('.', "").lowercase() in setOf("md", "markdown")

/** [quoted]: color of text in quotes (“…” 「…」); unspecified while that highlight is off. */
internal data class WorkspaceMarkdownPalette(
    val marker: Color,
    val link: Color,
    val quote: Color,
    val code: Color,
    val tableHeader: Color = Color.Unspecified,
    val quoted: Color = Color.Unspecified,
    val selection: SpanStyle? = null,
)
internal fun workspaceMarkdownSpanStyle(span: WorkspaceMarkdownSpan, palette: WorkspaceMarkdownPalette, headingSizes: Boolean, baseSize: TextUnit): SpanStyle = when (span.style) {
    WorkspaceMarkdownStyle.HEADING -> SpanStyle(fontWeight = FontWeight.Bold,
        fontSize = if (headingSizes) baseSize * when (span.level) { 1 -> 1.6f; 2 -> 1.4f; 3 -> 1.2f; else -> 1.1f } else TextUnit.Unspecified)
    WorkspaceMarkdownStyle.BOLD -> SpanStyle(fontWeight = FontWeight.Bold)
    WorkspaceMarkdownStyle.ITALIC -> SpanStyle(fontStyle = FontStyle.Italic)
    WorkspaceMarkdownStyle.STRIKE -> SpanStyle(textDecoration = TextDecoration.LineThrough)
    WorkspaceMarkdownStyle.CODE -> SpanStyle(fontFamily = JetbrainsMono, background = palette.code)
    WorkspaceMarkdownStyle.LINK -> SpanStyle(color = palette.link, textDecoration = TextDecoration.Underline)
    WorkspaceMarkdownStyle.QUOTE -> SpanStyle(color = palette.quote, fontStyle = FontStyle.Italic)
    WorkspaceMarkdownStyle.LIST -> SpanStyle(fontWeight = FontWeight.Medium)
    WorkspaceMarkdownStyle.TASK -> SpanStyle(fontWeight = FontWeight.Bold)
    WorkspaceMarkdownStyle.TABLE -> SpanStyle(fontFamily = JetbrainsMono)
    WorkspaceMarkdownStyle.TABLE_HEADER -> SpanStyle(background = palette.tableHeader)
    WorkspaceMarkdownStyle.TABLE_DELIMITER -> SpanStyle(color = palette.marker.copy(alpha = 0.6f))
    WorkspaceMarkdownStyle.MARKER -> SpanStyle(color = palette.marker)
    WorkspaceMarkdownStyle.QUOTED -> SpanStyle(color = palette.quoted)
}

internal class ResolvedMarkdownStyles(
    val palette: WorkspaceMarkdownPalette,
    val headingSizes: Boolean,
    val baseSize: TextUnit,
) {
    private val heading1 = SpanStyle(fontWeight = FontWeight.Bold, fontSize = if (headingSizes) baseSize * 1.6f else TextUnit.Unspecified)
    private val heading2 = SpanStyle(fontWeight = FontWeight.Bold, fontSize = if (headingSizes) baseSize * 1.4f else TextUnit.Unspecified)
    private val heading3 = SpanStyle(fontWeight = FontWeight.Bold, fontSize = if (headingSizes) baseSize * 1.2f else TextUnit.Unspecified)
    private val headingOther = SpanStyle(fontWeight = FontWeight.Bold, fontSize = if (headingSizes) baseSize * 1.1f else TextUnit.Unspecified)
    private val bold = SpanStyle(fontWeight = FontWeight.Bold)
    private val italic = SpanStyle(fontStyle = FontStyle.Italic)
    private val strike = SpanStyle(textDecoration = TextDecoration.LineThrough)
    private val code = SpanStyle(fontFamily = JetbrainsMono, background = palette.code)
    private val link = SpanStyle(color = palette.link, textDecoration = TextDecoration.Underline)
    private val quote = SpanStyle(color = palette.quote, fontStyle = FontStyle.Italic)
    private val list = SpanStyle(fontWeight = FontWeight.Medium)
    private val task = SpanStyle(fontWeight = FontWeight.Bold)
    private val table = SpanStyle(fontFamily = JetbrainsMono)
    private val tableHeader = SpanStyle(background = palette.tableHeader)
    private val tableDelimiter = SpanStyle(color = palette.marker.copy(alpha = 0.6f))
    private val marker = SpanStyle(color = palette.marker)
    val quoted = SpanStyle(color = palette.quoted)

    fun forSpan(span: WorkspaceMarkdownSpan): SpanStyle = when (span.style) {
        WorkspaceMarkdownStyle.HEADING -> when (span.level) {
            1 -> heading1
            2 -> heading2
            3 -> heading3
            else -> headingOther
        }
        WorkspaceMarkdownStyle.BOLD -> bold
        WorkspaceMarkdownStyle.ITALIC -> italic
        WorkspaceMarkdownStyle.STRIKE -> strike
        WorkspaceMarkdownStyle.CODE -> code
        WorkspaceMarkdownStyle.LINK -> link
        WorkspaceMarkdownStyle.QUOTE -> quote
        WorkspaceMarkdownStyle.LIST -> list
        WorkspaceMarkdownStyle.TASK -> task
        WorkspaceMarkdownStyle.TABLE -> table
        WorkspaceMarkdownStyle.TABLE_HEADER -> tableHeader
        WorkspaceMarkdownStyle.TABLE_DELIMITER -> tableDelimiter
        WorkspaceMarkdownStyle.MARKER -> marker
        WorkspaceMarkdownStyle.QUOTED -> quoted
    }

    companion object {
        val HiddenRuleStyle = SpanStyle(color = Color.Transparent)
        val HiddenTableStyle = SpanStyle(
            color = Color.Transparent,
            background = Color.Transparent,
            fontSize = 0.1.sp,
            letterSpacing = 0.sp,
            textDecoration = TextDecoration.None,
        )
    }
}

internal class RebaseMemo<T> {
    private var baseSource: String = ""
    private var baseItems: List<T> = emptyList()
    private var targetSnapshot: String = ""
    private var rebasedItems: List<T> = emptyList()

    fun get(
        source: String,
        items: List<T>,
        current: CharSequence,
        rebase: (old: String, new: CharSequence, items: List<T>) -> List<T>,
    ): List<T> {
        if (items.isEmpty()) return emptyList()
        if (current.length == source.length && current.contentEquals(source)) {
            return items
        }
        if (baseItems === items && baseSource == source &&
            current.length == targetSnapshot.length && current.contentEquals(targetSnapshot)
        ) {
            return rebasedItems
        }
        val computed = rebase(source, current, items)
        baseSource = source
        baseItems = items
        targetSnapshot = current.toString()
        rebasedItems = computed
        return computed
    }
}

internal class WorkspaceEditorFlushController {
    var flushNow: () -> Unit = {}
    var hasPendingEdits by mutableStateOf(false)
}

internal const val WORKSPACE_TABLE_EDIT_DEBOUNCE_MS = 120L

/** Highlight inputs held in snapshot state. The [OutputTransformation] is a SINGLE remembered
 * instance: BasicTextField keys `remember(state, codepointTransformation, outputTransformation)`
 * for its TransformedTextFieldState and restarts the whole IME session (keyboard retract + popup)
 * whenever the instance changes. Foundation computes the transformed text via derivedStateOf, so
 * snapshot reads inside transformOutput already drive refresh — a stable instance loses nothing.
 * Styles ONLY: no buffer insert/delete/replace; source and display UTF-16 offsets are identical.
 */
private class WorkspaceMarkdownHighlightState {
    var analysis by mutableStateOf<WorkspaceMarkdownAnalysis?>(null)
    /** Quoted-text spans and the source they were found in (re-anchored like [analysis]). */
    var quotes by mutableStateOf<Pair<String, List<WorkspaceMarkdownSpan>>?>(null)
    var markdown by mutableStateOf(false)
    var qubaguActive by mutableStateOf(false)
    var outerFocused by mutableStateOf(false)
    var density by mutableStateOf(Density(1f))
    var match by mutableStateOf(SpanStyle())
    var currentMatch by mutableStateOf(SpanStyle())
    var palette by mutableStateOf(WorkspaceMarkdownPalette(Color.Unspecified, Color.Unspecified, Color.Unspecified, Color.Unspecified))
    var headingSizes by mutableStateOf(false)
    var baseSize by mutableStateOf(13.sp)
    var qubagu by mutableStateOf<List<WorkspaceQubaguMark>>(emptyList())
    var qubaguPending by mutableStateOf(SpanStyle())
    var qubaguPendingAlt by mutableStateOf(SpanStyle())
    var qubaguApplied by mutableStateOf(SpanStyle())

    private var cachedStyles: ResolvedMarkdownStyles? = null
    private val spanMemo = RebaseMemo<WorkspaceMarkdownSpan>()
    private val quoteMemo = RebaseMemo<WorkspaceMarkdownSpan>()
    private val ruleMemo = RebaseMemo<IntRange>()

    fun styles(): ResolvedMarkdownStyles {
        val p = palette
        val hs = headingSizes
        val bs = baseSize
        val existing = cachedStyles
        if (existing != null && existing.palette == p && existing.headingSizes == hs && existing.baseSize == bs) {
            return existing
        }
        return ResolvedMarkdownStyles(p, hs, bs).also { cachedStyles = it }
    }

    fun rebasedSpans(result: WorkspaceMarkdownAnalysis, current: CharSequence): List<WorkspaceMarkdownSpan> =
        spanMemo.get(result.source, result.spans, current) { old, new, items ->
            items.rebased(old, new, result.maxSpanEnd)
        }

    fun rebasedQuotes(source: String, spans: List<WorkspaceMarkdownSpan>, current: CharSequence): List<WorkspaceMarkdownSpan> =
        quoteMemo.get(source, spans, current) { old, new, items ->
            items.rebased(old, new, items.lastOrNull()?.end ?: 0)
        }

    fun rebasedRules(result: WorkspaceMarkdownAnalysis, current: CharSequence): List<IntRange> =
        ruleMemo.get(result.source, result.rules, current) { old, new, items ->
            items.rebasedRanges(old, new, items.lastOrNull()?.let { it.last + 1 } ?: 0)
        }
}

internal class LiveTableSlot(
    val id: Int,
    start: Int,
    endExclusive: Int,
    lineIndent: String,
    table: WorkspaceMarkdownTable,
) {
    var start by mutableIntStateOf(start)
    var endExclusive by mutableIntStateOf(endExclusive)
    var lineIndent by mutableStateOf(lineIndent)
    var table by mutableStateOf(table)
    /**
     * Bumped when [table] is replaced by something other than this slot's own cell edits (the source
     * changed under it, or a row/column was inserted or removed). A focused cell re-reads its text
     * only then: its own edits come back as `raw` a frame later, behind newer typing.
     */
    var externalRevision by mutableIntStateOf(0)
    var measuredHeightPx by mutableIntStateOf(0)
    var rawMode by mutableStateOf(false)
    var focusedCell by mutableStateOf<Pair<Int, Int>?>(null)
    var requestingCellFocus by mutableStateOf(false)
    var dirty: Boolean = false
    var debounceJob: Job? = null

    fun updateMeasuredHeight(heightPx: Int) {
        if (heightPx <= 0) return
        if (measuredHeightPx == 0 || abs(heightPx - measuredHeightPx) > 1) {
            measuredHeightPx = heightPx
        }
    }
}

internal class WorkspaceLiveTableCoordinator(
    private val state: TextFieldState,
    initialScope: CoroutineScope,
    initialFlushController: WorkspaceEditorFlushController = WorkspaceEditorFlushController(),
    private val isLocked: () -> Boolean = { false },
    private val isOuterFocused: () -> Boolean = { false },
    private val onSourceApplied: (String) -> Unit = {},
    private val onAfterEdit: () -> Unit = {},
) {
    private var scope: CoroutineScope = initialScope
    var flushController: WorkspaceEditorFlushController = initialFlushController
        private set
    val slots = mutableStateListOf<LiveTableSlot>()
    private var nextSlotId = 1
    var baseText: String = state.text.toString()
        private set
    var lastSelfEditedSource: String? = null
        private set
    val flushAction: () -> Unit = ::flushPendingEdits

    init {
        flushController.flushNow = flushAction
    }

    fun rebind(newScope: CoroutineScope, newController: WorkspaceEditorFlushController) {
        scope = newScope
        if (flushController !== newController) {
            flushController = newController
            refreshPendingFlag()
        }
        newController.flushNow = flushAction
    }

    private fun refreshPendingFlag() {
        val anyDirty = slots.any { it.dirty }
        if (flushController.hasPendingEdits != anyDirty) {
            flushController.hasPendingEdits = anyDirty
        }
    }

    fun clearAll() {
        for (slot in slots) {
            slot.debounceJob?.cancel()
            slot.debounceJob = null
            slot.dirty = false
        }
        if (slots.isNotEmpty()) slots.clear()
        if (flushController.hasPendingEdits) flushController.hasPendingEdits = false
    }

    fun cancelPendingEdits() {
        for (slot in slots) {
            slot.debounceJob?.cancel()
            slot.debounceJob = null
            slot.dirty = false
        }
        if (flushController.hasPendingEdits) flushController.hasPendingEdits = false
    }

    fun flushPendingEdits() {
        for (slot in slots.toList()) {
            slot.debounceJob?.cancel()
            slot.debounceJob = null
            if (slot.dirty) {
                slot.dirty = false
                applyTableEdit(slot, slot.table)
            }
        }
        if (flushController.hasPendingEdits) flushController.hasPendingEdits = false
    }

    fun onCellEdited(slot: LiveTableSlot, row: Int, col: Int, editedText: String) {
        if (isLocked()) return
        val updated = WorkspaceMarkdownTables.updateCell(slot.table, row, col, editedText)
        if (updated == slot.table && !slot.dirty) return
        slot.table = updated
        slot.dirty = true
        flushController.hasPendingEdits = true
        slot.debounceJob?.cancel()
        slot.debounceJob = scope.launch {
            delay(WORKSPACE_TABLE_EDIT_DEBOUNCE_MS)
            slot.debounceJob = null
            if (slot.dirty) {
                slot.dirty = false
                refreshPendingFlag()
                applyTableEdit(slot, slot.table)
            }
        }
    }

    /** Inserts or removes rows/columns: cells move, so a focused cell must re-read its text. */
    fun applyStructuralEdit(slot: LiveTableSlot, updated: WorkspaceMarkdownTable) {
        slot.externalRevision++
        applyTableEdit(slot, updated)
    }

    fun applyTableEdit(slot: LiveTableSlot, updated: WorkspaceMarkdownTable) {
        slot.debounceJob?.cancel()
        slot.debounceJob = null
        slot.dirty = false
        refreshPendingFlag()
        if (isLocked()) return
        val currentSource = state.text.toString()
        val resolvedRange = if (currentSource == baseText) {
            slot.start until slot.endExclusive
        } else {
            rebaseHalfOpenRange(slot.start, slot.endExclusive, baseText, currentSource)
        } ?: return
        val oldStart = resolvedRange.first
        val oldEnd = resolvedRange.last + 1
        if (oldStart < 0 || oldEnd > currentSource.length || oldStart >= oldEnd) return
        val newline = if ("\r\n" in currentSource) "\r\n" else "\n"
        val formatted = WorkspaceMarkdownTables.format(updated, newline, slot.lineIndent)
        val oldSlice = currentSource.substring(oldStart, oldEnd)
        slot.table = updated
        if (formatted == oldSlice) {
            slot.start = oldStart
            slot.endExclusive = oldEnd
            baseText = currentSource
            return
        }
        val delta = formatted.length - (oldEnd - oldStart)
        slot.start = oldStart
        slot.endExclusive = oldEnd + delta
        for (other in slots) {
            if (other !== slot && other.start >= oldEnd) {
                other.start += delta
                other.endExclusive += delta
            }
        }
        val nextSource = currentSource.substring(0, oldStart) + formatted + currentSource.substring(oldEnd)
        lastSelfEditedSource = nextSource
        baseText = nextSource
        val prevSel = state.selection
        val outerFocusedNow = isOuterFocused()
        state.edit {
            replace(oldStart, oldEnd, formatted)
            selection = when {
                prevSel.max <= oldStart -> prevSel
                prevSel.min >= oldEnd -> TextRange(
                    (prevSel.start + delta).coerceIn(0, length),
                    (prevSel.end + delta).coerceIn(0, length),
                )
                !outerFocusedNow -> TextRange(oldStart.coerceIn(0, length))
                else -> TextRange(selection.start.coerceIn(0, length), selection.end.coerceIn(0, length))
            }
        }
        onAfterEdit()
        onSourceApplied(nextSource)
    }

    fun effectiveRange(slot: LiveTableSlot, liveText: CharSequence): IntRange? {
        val base = baseText
        if (liveText.length == base.length && liveText.contentEquals(base)) {
            return if (slot.start in 0 until slot.endExclusive && slot.endExclusive <= liveText.length) {
                slot.start until slot.endExclusive
            } else null
        }
        return rebaseHalfOpenRange(slot.start, slot.endExclusive, base, liveText)
    }

    fun onObservedTextChange(textStr: String, markdown: Boolean) {
        // 只认紧跟在自身写入之后的那一次：之后撤销/重做回到同一文本是外部改动，坐标要重新对齐
        val selfEdited = lastSelfEditedSource
        lastSelfEditedSource = null
        if (!markdown) {
            baseText = textStr
            clearAll()
            return
        }
        if (textStr == selfEdited) {
            baseText = textStr
            return
        }
        val prev = baseText
        // Commands and undo/redo sync the text right away; the collector may report it again.
        if (prev == textStr) return
        baseText = textStr
        cancelPendingEdits()
        if (slots.isEmpty()) return
        val shortest = minOf(prev.length, textStr.length)
        var prefix = 0
        while (prefix < shortest && prev[prefix] == textStr[prefix]) prefix++
        var suffix = 0
        while (suffix < shortest - prefix && prev[prev.length - 1 - suffix] == textStr[textStr.length - 1 - suffix]) suffix++
        val oldEditEnd = prev.length - suffix
        val delta = textStr.length - prev.length
        val firstTableStart = slots.minOf { it.start }
        val lastTableEnd = slots.maxOf { it.endExclusive }
        if (prefix > lastTableEnd) return
        if (oldEditEnd < firstTableStart) {
            for (slot in slots) {
                slot.start += delta
                slot.endExclusive += delta
            }
            return
        }
        val rebased = slots.map { it.start until it.endExclusive }.rebasedRanges(prev, textStr)
        syncFromRanges(rebased, textStr)
    }

    fun syncFromRanges(ranges: List<IntRange>, currentText: CharSequence, markdown: Boolean = true) {
        val textStr = currentText.toString()
        baseText = textStr
        if (!markdown || textStr.length > WorkspaceMarkdownAnalyzer.MAX_SOURCE_CHARS) {
            clearAll()
            return
        }
        val matchedExisting = HashSet<LiveTableSlot>()
        val nextSlots = ArrayList<LiveTableSlot>(ranges.size)
        var totalCells = 0
        for (range in ranges) {
            val rawStart = range.first
            val e = WorkspaceMarkdownTables.trimTableEnd(textStr, range.last + 1)
            val (s, indent) = WorkspaceMarkdownTables.extractLeadingLineIndent(textStr, rawStart, e) ?: continue
            val parsed = WorkspaceMarkdownTables.parse(textStr.substring(s, e)) ?: continue
            totalCells += (parsed.rows.size + 1) * parsed.columnCount
            if (totalCells > WorkspaceMarkdownTables.MAX_CELLS) break
            val reuse = slots.firstOrNull { existing ->
                existing !in matchedExisting && (existing.start == s || (existing.start < e && existing.endExclusive > s))
            }
            if (reuse != null) {
                matchedExisting += reuse
                reuse.start = s
                reuse.endExclusive = e
                reuse.lineIndent = indent
                if (!reuse.dirty && reuse.table != parsed) {
                    reuse.table = parsed
                    reuse.externalRevision++
                }
                nextSlots += reuse
            } else {
                nextSlots += LiveTableSlot(nextSlotId++, s, e, indent, parsed)
            }
        }
        for (old in slots) {
            if (old !in matchedExisting) {
                old.debounceJob?.cancel()
                old.debounceJob = null
                old.dirty = false
            }
        }
        if (slots.size != nextSlots.size || slots.indices.any { slots[it] !== nextSlots[it] }) {
            slots.clear()
            slots.addAll(nextSlots)
        }
        refreshPendingFlag()
    }
}

/** One state per loaded document, supplied by VM (never rememberTextFieldState / full Bundle).
 * This fork's public edit -> commitEdit calls recordEditForUndo(NeverMerge). Toolbar and IME use
 * ONE native undoState, not a parallel custom stack. See task-two-android-decisions.md for bytecode
 * evidence. Device IME/compose-region behavior still needs instrumentation / actual device checks.
 *
 * Also hosts the find bar (matches highlighted through the same OutputTransformation, the current one
 * scrolled into view) and auto-closing pairs (an InputTransformation, so only user input is affected)
 * with their fill box drawn over the text from the text layout.
 */
@Composable
internal fun WorkspaceMarkdownEditor(
    state: TextFieldState,
    markdown: Boolean,
    modifier: Modifier = Modifier,
    scene: ReadingScene = ReadingScene.EDIT,
    onViewport: ((IntSize) -> Unit)? = null,
    readOnly: Boolean = false,
    /** Non-null offers 排版 in the toolbar (Markdown and plain text files). */
    formatKind: WorkspaceFormatKind? = null,
    onSourceChange: (String) -> Unit = {},
    /** Source offsets of a selection to refine; null hides 推敲 from the selection menu and toolbar. */
    onTuiqiao: ((start: Int, end: Int) -> Unit)? = null,
    onZaizao: ((start: Int, end: Int) -> Unit)? = null,
    onTranslate: (() -> Unit)? = null,
    /** False while the editor is the off-screen side of the editor page: its find bar leaves the back key alone. */
    active: Boolean = true,
    /** Non-null offers 八股 in the toolbar; while its marks are shown the text is read-only and a tap on a mark opens it. */
    qubagu: WorkspaceEditorQubagu? = null,
    /** Non-null offers 节拍 in the toolbar. */
    onBeats: (() -> Unit)? = null,
    /** Non-null offers 历史 (the file's version history) in the toolbar. */
    onHistory: (() -> Unit)? = null,
    /** Selected and scrolled into view once the text is laid out, then [onRevealed]. */
    reveal: TextRange? = null,
    onRevealed: () -> Unit = {},
    /** The whole chapter is locked as final: read-only, the toolbar keeps only what still works (find, history). */
    chapterLocked: Boolean = false,
    /** Locked passages: a bar in the left margin beside every visual line of each. */
    lockedRanges: Collection<IntRange> = emptyList(),
    /** Lock or unlock the selected paragraphs from the selection menu; null = not offered. */
    lockMenu: WorkspaceEditorLockMenu? = null,
    /** Shown in the find bar (the status bar hides while the keyboard is up). */
    findLock: (@Composable () -> Unit)? = null,
    /** A tap on the read-only text (not consumed: the caret and selection still work). */
    onReadOnlyTap: (() -> Unit)? = null,
    /** False hides the workspace formatting toolbar (e.g. compact Notes view). */
    showToolbar: Boolean = true,
    placeholder: (@Composable () -> Unit)? = null,
    flushController: WorkspaceEditorFlushController? = null,
    position: WorkspaceEditorPosition? = null,
    onQuote: ((String) -> Unit)? = null,
    onHistoryStep: ((redo: Boolean) -> Unit)? = null,
    fileActions: (@Composable () -> Unit)? = null,
) {
    val qubaguActive = qubagu?.active == true
    val locked = readOnly || qubaguActive
    // Taps on marks focus the read-only field; drop that focus when the marks close, or the keyboard would pop up.
    val focusManager = LocalFocusManager.current
    val outerFocusRequester = remember { FocusRequester() }
    var outerFocused by remember { mutableStateOf(false) }
    var wasQubaguActive by remember { mutableStateOf(false) }
    LaunchedEffect(qubaguActive) {
        if (wasQubaguActive && !qubaguActive && outerFocused) focusManager.clearFocus()
        wasQubaguActive = qubaguActive
    }
    val headingSizes = LocalSettings.current.displaySetting.workspaceMarkdownHeadingSizes
    val autoPair = LocalSettings.current.displaySetting.workspaceEditorAutoPair
    val sourceChanged by rememberUpdatedState(onSourceChange)
    val highlight = remember(state) { WorkspaceMarkdownHighlightState() }
    val find = remember(state) { WorkspaceFindState() }
    val pairs = remember(state) { WorkspacePairBoxState() }
    val layout = remember(state) { WorkspaceEditorLayout() }
    val scroll = remember(state) { ScrollState(0) }
    if (position != null) {
        LaunchedEffect(state, position) {
            snapshotFlow { if (outerFocused) state.selection else null }.collect { selection ->
                if (selection != null) {
                    position.selection = selection
                    position.placed = true
                    position.generation++
                }
            }
        }
        LaunchedEffect(state, position) {
            var width: Int? = null
            snapshotFlow { Triple(layout.result, layout.viewportHeight, scroll.value) }.collect { (result, height, y) ->
                if (result == null || height <= 0f || result.size.width <= 0) return@collect
                val resize = width != result.size.width
                width = result.size.width
                if (resize && !outerFocused && position.lineStart in 1..result.layoutInput.text.length) {
                    val line = result.getLineForOffset(position.lineStart)
                    val top = result.getLineTop(line)
                    val height = result.getLineBottom(line) - top
                    scroll.scrollTo((top + height * position.fraction).roundToInt())
                } else {
                    val line = result.getLineForVerticalPosition(y.toFloat())
                    position.lineStart = result.getLineStart(line)
                    val top = result.getLineTop(line)
                    position.fraction = ((y - top) / (result.getLineBottom(line) - top).coerceAtLeast(1f)).coerceIn(0f, 1f)
                }
            }
        }
    }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val toaster = if (showToolbar) LocalToaster.current else null
    val resources = LocalResources.current
    val density = LocalDensity.current
    val effectiveFlushController = flushController ?: remember(state) { WorkspaceEditorFlushController() }
    val latestLocked by rememberUpdatedState(locked)
    val latestOuterFocused by rememberUpdatedState(outerFocused)
    var lastNotifiedSource by remember(state) { mutableStateOf<String?>(null) }
    val tableCoord = remember(state) {
        WorkspaceLiveTableCoordinator(
            state = state,
            initialScope = scope,
            initialFlushController = effectiveFlushController,
            isLocked = { latestLocked },
            isOuterFocused = { latestOuterFocused },
            onSourceApplied = { nextSource ->
                lastNotifiedSource = nextSource
                sourceChanged(nextSource)
            },
            onAfterEdit = pairs::clear,
        )
    }
    tableCoord.rebind(scope, effectiveFlushController)
    val liveTables = tableCoord.slots
    fun flushPendingTableEdits() = tableCoord.flushPendingEdits()
    val latestFlush by rememberUpdatedState(::flushPendingTableEdits)

    DisposableEffect(tableCoord, effectiveFlushController) {
        effectiveFlushController.flushNow = tableCoord.flushAction
        onDispose {
            tableCoord.flushPendingEdits()
            if (effectiveFlushController.flushNow === tableCoord.flushAction) {
                effectiveFlushController.flushNow = {}
            }
        }
    }

    fun syncObservedText(textStr: String = state.text.toString()) {
        if (textStr != lastNotifiedSource) {
            lastNotifiedSource = textStr
            sourceChanged(textStr)
        }
        tableCoord.onObservedTextChange(textStr, markdown)
    }
    // contentEquals dedups selection-only changes: every TextFieldState edit, even a pure cursor
    // move, replaces the text object (buffer.toString()), so identity checks would fire needlessly.
    LaunchedEffect(state, markdown) {
        if (!markdown) tableCoord.clearAll()
        snapshotFlow { state.text }
            .distinctUntilChanged { a, b -> a === b || (a.length == b.length && a.contentEquals(b)) }
            .collect { syncObservedText(it.toString()) }
    }
    // After a toolbar command or undo/redo. Undo right after flushing a pending cell edit (one tap) ends
    // on the text the collector saw last, so it never fires and the tables would keep the undone edit.
    fun syncAfterCommand() {
        pairs.clear()
        syncObservedText()
    }
    // The last analysis stays on screen while typing (re-anchored by the transformation below);
    // a fresh one replaces it once input pauses. The first analysis of a document is not delayed.
    LaunchedEffect(state, markdown) {
        if (!markdown) {
            highlight.analysis = null
            tableCoord.clearAll()
            return@LaunchedEffect
        }
        snapshotFlow { state.text }
            .distinctUntilChanged { a, b -> a === b || (a.length == b.length && a.contentEquals(b)) }
            .collectLatest { source ->
                if (source.length > WorkspaceMarkdownAnalyzer.MAX_SOURCE_CHARS) {
                    highlight.analysis = null
                    tableCoord.clearAll()
                    return@collectLatest
                }
                if (highlight.analysis != null) delay(120)
                val analyzedResult = withContext(Dispatchers.Default) {
                    val analyzed = source.toString()
                    val job = currentCoroutineContext()
                    val deadline = System.nanoTime() + 300_000_000L
                    try {
                        WorkspaceMarkdownAnalyzer.analyze(analyzed) {
                            job.ensureActive()
                            if (System.nanoTime() > deadline) throw MarkdownAnalysisBudgetExceeded()
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        WorkspaceMarkdownAnalysis(analyzed, emptyList(), emptyList(), true)
                    }
                }
                highlight.analysis = analyzedResult
                val liveNow = state.text
                if (!analyzedResult.plainFallback) {
                    val maxTableEnd = analyzedResult.tables.lastOrNull()?.let { it.last + 1 } ?: 0
                    tableCoord.syncFromRanges(
                        analyzedResult.tables.rebasedRanges(analyzedResult.source, liveNow, maxTableEnd),
                        liveNow,
                        markdown = true,
                    )
                } else {
                    tableCoord.clearAll()
                }
            }
    }

    // Quoted text of prose files (Markdown, plain text): found off the main thread once input pauses and
    // re-anchored meanwhile, like the Markdown spans; code spans of the latest analysis are skipped.
    val quotesOn = formatKind != null && workspaceQuotedTextColor().isSpecified
    LaunchedEffect(state, quotesOn) {
        highlight.quotes = null
        if (!quotesOn) return@LaunchedEffect
        snapshotFlow { state.text }
            .distinctUntilChanged { a, b -> a === b || (a.length == b.length && a.contentEquals(b)) }
            .collectLatest { source ->
                if (source.length > WorkspaceMarkdownAnalyzer.MAX_SOURCE_CHARS) {
                    highlight.quotes = null
                    return@collectLatest
                }
                if (highlight.quotes != null) delay(120)
                val text = source.toString()
                val code = highlight.analysis?.let { it.spans.rebased(it.source, text, it.maxSpanEnd) }.orEmpty()
                highlight.quotes = text to withContext(Dispatchers.Default) { workspaceQuotedSpans(text, code) }
            }
    }

    /** Selects the current match in the editor (no undo step) and scrolls it into view. */
    fun revealMatch() {
        val start = find.currentStart ?: return
        val end = start + find.matchLength
        if (end > state.text.length) return
        state.edit { selection = TextRange(start, end) }
        scope.launch { layout.scrollIntoView(scroll, start) }
    }
    LaunchedEffect(reveal) {
        if (reveal == null || reveal.max > state.text.length) return@LaunchedEffect
        // The field's first layout comes a frame or two after the text is loaded.
        withTimeoutOrNull(2_000) {
            while (layout.viewportHeight <= 0f || layout.result?.layoutInput?.text?.length != state.text.length) withFrameNanos { }
        }
        state.edit { selection = reveal }
        layout.scrollIntoView(scroll, reveal.min)
        onRevealed()
    }
    // Matches follow the text, the query and the case option. Only a new query / option or a replacement
    // moves the editor to a match: typing in the editor with the bar open never jumps the caret.
    LaunchedEffect(state, find) {
        var lastQuery: String? = null
        var lastCase = false
        snapshotFlow { if (!find.open) null else Triple(state.text, find.query.text.toString(), find.caseSensitive) }
            // Selecting a match replaces the text object too: compare contents, not identity.
            .distinctUntilChanged { a, b ->
                a === b || a != null && b != null && a.second == b.second && a.third == b.third &&
                    (a.first === b.first || a.first.length == b.first.length && a.first.contentEquals(b.first))
            }
            .collectLatest { key ->
                if (key == null) {
                    find.matches = IntArray(0)
                    find.matchedFor = null
                    find.current = -1
                    lastQuery = null
                    return@collectLatest
                }
                val (text, query, caseSensitive) = key
                if (lastQuery != null) delay(80)
                val matches = withContext(Dispatchers.Default) { workspaceFindMatches(text, query, caseSensitive) }
                val queryChanged = query != lastQuery || caseSensitive != lastCase
                val anchor = find.pendingAnchor ?: if (queryChanged) (find.currentStart ?: state.selection.min) else (find.currentStart ?: 0)
                val reveal = queryChanged || find.pendingAnchor != null
                find.pendingAnchor = null
                lastQuery = query
                lastCase = caseSensitive
                find.matchLength = query.length
                find.matches = matches
                find.matchedFor = query to caseSensitive
                find.current = workspaceFindCurrent(matches, anchor)
                if (reveal) revealMatch()
            }
    }
    fun step(delta: Int) {
        flushPendingTableEdits()
        val count = find.matches.size
        if (count == 0) return
        find.current = (find.current + delta).mod(count)
        revealMatch()
    }
    fun replaceCurrent() {
        flushPendingTableEdits()
        val start = find.currentStart ?: return
        val length = find.matchLength
        val query = find.query.text
        if (length == 0 || start + length > state.text.length ||
            !state.text.regionMatches(start, query, 0, length, ignoreCase = !find.caseSensitive)) return
        val replacement = find.replacement.text.toString()
        find.pendingAnchor = start + replacement.length
        state.edit {
            replace(start, start + length, replacement)
            selection = TextRange(start, start + replacement.length)
        }
        pairs.clear()
    }
    fun replaceAll() {
        flushPendingTableEdits()
        val query = find.query.text.toString()
        if (query.isEmpty()) return
        val matches = workspaceFindMatches(state.text, query, find.caseSensitive, limit = Int.MAX_VALUE)
        if (matches.isEmpty()) return
        val replacement = find.replacement.text.toString()
        // One edit: one undo step for the whole replacement.
        state.edit { for (start in matches.reversed()) replace(start, start + query.length, replacement) }
        pairs.clear()
        val message = resources.getString(R.string.workspace_find_replaced, matches.size)
        if (toaster != null) toaster.show(message, type = ToastType.Success)
        else Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
    fun openFind() {
        flushPendingTableEdits()
        val selection = state.selection
        val prefill = if (selection.collapsed || selection.length > 200) null
        else state.text.substring(selection.min, selection.max).takeIf { '\n' !in it }
        // A query taken from the selection starts at that occurrence.
        if (prefill != null && find.open && prefill == find.query.text.toString()) {
            find.current = workspaceFindCurrent(find.matches, selection.min)
            revealMatch()
        } else if (prefill != null) find.pendingAnchor = selection.min
        find.show(prefill)
    }
    if (LocalOnBackPressedDispatcherOwner.current != null) {
        BackHandler(enabled = find.open && active, onBack = find::close)
    }

    // Pairs: the box stack follows user input here; a caret leaving a box (tap, arrow keys, an edit
    // elsewhere) is caught by the validation below.
    pairs.enabled = autoPair && !readOnly
    val pairTransformation = remember(state) {
        InputTransformation {
            if (!pairs.enabled || changes.changeCount == 0) return@InputTransformation
            if (changes.changeCount > 1) {
                pairs.boxes = emptyList()
                return@InputTransformation
            }
            val range = changes.getRange(0)
            val original = changes.getOriginalRange(0)
            val outcome = WorkspacePairs.onInput(
                originalText, originalSelection.min..originalSelection.max,
                asCharSequence(), selection.min..selection.max,
                WorkspacePairs.Change(range.min, range.max, original.min, original.max), pairs.boxes,
            )
            outcome.fix?.let {
                replace(it.start, it.end, it.replacement)
                selection = TextRange(it.caret)
            }
            pairs.boxes = outcome.boxes
        }
    }
    LaunchedEffect(state) {
        snapshotFlow { state.text to state.selection }.collect { (text, selection) ->
            val boxes = pairs.boxes
            if (boxes.isNotEmpty()) {
                val valid = WorkspacePairs.validate(text, selection.min..selection.max, boxes)
                if (valid != boxes) pairs.boxes = valid
            }
        }
    }
    LaunchedEffect(autoPair) { if (!autoPair) pairs.clear() }

    val oversized by remember(state) { derivedStateOf { state.text.length > WorkspaceMarkdownAnalyzer.MAX_SOURCE_CHARS } }
    LaunchedEffect(state) {
        snapshotFlow { state.selection to liveTables.toList() }.collect { (sel, slots) ->
            for (slot in slots) {
                if (slot.rawMode && !(sel.min <= slot.endExclusive && sel.max >= slot.start)) {
                    slot.rawMode = false
                }
            }
        }
    }
    val overlaidSlots by remember(state) {
        derivedStateOf {
            if (!highlight.markdown || oversized || highlight.analysis?.plainFallback == true || find.open || highlight.qubaguActive) {
                emptyList()
            } else if (liveTables.isEmpty()) {
                emptyList()
            } else {
                val sel = state.selection
                val isOuterFocused = highlight.outerFocused
                val liveText = state.text
                liveTables.filter { slot ->
                    val r = tableCoord.effectiveRange(slot, liveText)
                    val s = r?.first ?: slot.start
                    val e = r?.let { it.last + 1 } ?: slot.endExclusive
                    !slot.rawMode && (
                        slot.focusedCell != null ||
                            slot.requestingCellFocus ||
                            !(isOuterFocused && sel.min < e && sel.max > s)
                        )
                }
            }
        }
    }

    // Single remembered instance: see WorkspaceMarkdownHighlightState doc. Recreating this on
    // recomposition restarts the IME session and makes the keyboard retract and pop back up.
    val transformation = remember(state) {
        OutputTransformation {
            val seq = asCharSequence()
            val length = seq.length
            val styles = highlight.styles()
            val slots = overlaidSlots
            var hiddenRanges: IntArray? = null
            var hiddenCount = 0
            if (slots.isNotEmpty()) {
                val arr = IntArray(slots.size * 2)
                for (i in slots.indices) {
                    val slot = slots[i]
                    val r = tableCoord.effectiveRange(slot, seq) ?: continue
                    val s = r.first
                    val e = r.last + 1
                    if (s < 0 || e > length || s >= e) continue
                    if (s > 0 && seq[s - 1] != '\n') continue
                    arr[hiddenCount * 2] = s
                    arr[hiddenCount * 2 + 1] = e
                    hiddenCount++
                }
                if (hiddenCount > 0) hiddenRanges = arr
            }
            fun addStyleSkippingHidden(style: SpanStyle, start: Int, end: Int) {
                val hr = hiddenRanges
                if (hr == null || hiddenCount == 0) {
                    addStyle(style, start, end)
                    return
                }
                var cur = start
                for (i in 0 until hiddenCount) {
                    val hs = hr[i * 2]
                    val he = hr[i * 2 + 1]
                    if (he <= cur) continue
                    if (hs >= end) break
                    if (cur < hs) addStyle(style, cur, hs)
                    cur = maxOf(cur, he)
                    if (cur >= end) return
                }
                if (cur < end) addStyle(style, cur, end)
            }

            val result = highlight.analysis
            if (highlight.markdown && result != null && !result.plainFallback) {
                for (span in highlight.rebasedSpans(result, seq)) {
                    if (span.start < span.end && span.end <= length) {
                        addStyleSkippingHidden(styles.forSpan(span), span.start, span.end)
                    }
                }
            }
            highlight.quotes?.let { (source, quoteSpans) ->
                val quotedStyle = styles.quoted
                for (span in highlight.rebasedQuotes(source, quoteSpans, seq)) {
                    if (span.start < span.end && span.end <= length) {
                        addStyleSkippingHidden(quotedStyle, span.start, span.end)
                    }
                }
            }
            if (find.open) {
                val matchLen = find.matchLength
                val query = find.query.text
                val matches = find.matches
                val current = find.current
                if (matchLen > 0 && query.length == matchLen) {
                    // Far-away matches of a huge result set are left plain: thousands of spans would slow every frame.
                    val shown = if (matches.size <= MAX_HIGHLIGHTED_MATCHES) matches.indices
                    else (current - MAX_HIGHLIGHTED_MATCHES / 2).coerceAtLeast(0).let { it until minOf(matches.size, it + MAX_HIGHLIGHTED_MATCHES) }
                    for (i in shown) {
                        val start = matches[i]
                        if (start + matchLen > length || !seq.regionMatches(start, query, 0, matchLen, ignoreCase = !find.caseSensitive)) continue
                        addStyle(if (i == current) highlight.currentMatch else highlight.match, start, start + matchLen)
                    }
                }
            }
            // Two pending marks back to back would read as one: the second of such a pair gets the lighter tint.
            var previousEnd = -1
            var lighter = false
            for (mark in highlight.qubagu) {
                if (mark.end > length || mark.start >= mark.end) continue
                lighter = mark.start == previousEnd && !lighter
                previousEnd = mark.end
                val style = when {
                    mark.applied != null -> highlight.qubaguApplied
                    lighter -> highlight.qubaguPendingAlt
                    else -> highlight.qubaguPending
                }
                addStyle(style, mark.start, mark.end)
            }
            styles.palette.selection?.let { style ->
                // Compose also transforms the previous buffer when reporting undo/redo to the IME.
                val selected = selection
                if (!selected.collapsed && !(find.open && find.currentStart == selected.min && find.matchLength == selected.length)) {
                    addStyleSkippingHidden(style, selected.min, selected.max)
                }
            }
            if (highlight.markdown && length <= WorkspaceMarkdownAnalyzer.MAX_SOURCE_CHARS &&
                result != null && !result.plainFallback && result.rules.isNotEmpty()
            ) {
                val sel = selection
                val isOuterFocused = highlight.outerFocused
                for (rule in highlight.rebasedRules(result, seq)) {
                    if (isOuterFocused && sel.min <= rule.last + 1 && sel.max >= rule.first) continue
                    val s = rule.first
                    val e = (rule.last + 1).coerceAtMost(length)
                    if (s in 0 until e) addStyleSkippingHidden(ResolvedMarkdownStyles.HiddenRuleStyle, s, e)
                }
            }
            if (hiddenRanges != null) {
                val currentDensity = highlight.density
                for (i in slots.indices) {
                    val slot = slots[i]
                    val r = tableCoord.effectiveRange(slot, seq) ?: continue
                    val s = r.first
                    val e = r.last + 1
                    if (s < 0 || e > length || s >= e) continue
                    if (s > 0 && seq[s - 1] != '\n') continue
                    addStyle(ResolvedMarkdownStyles.HiddenTableStyle, s, e)
                    var lineCount = 1
                    for (idx in s until e) if (seq[idx] == '\n') lineCount++
                    var paraEnd = e
                    if (paraEnd < length && seq[paraEnd] == '\r') paraEnd++
                    if (paraEnd < length && seq[paraEnd] == '\n') paraEnd++
                    val effectiveHeightPx = if (slot.measuredHeightPx > 0) {
                        slot.measuredHeightPx
                    } else {
                        with(currentDensity) { (34.dp * (slot.table.rows.size + 1) + 8.dp).roundToPx() }
                    }
                    val lineHeightSp = with(currentDensity) { (effectiveHeightPx.toFloat() / lineCount).toSp() }
                    addStyle(ParagraphStyle(lineHeight = lineHeightSp), s, paraEnd)
                }
            }
        }
    }

    val tuiqiaoLabel = stringResource(R.string.tuiqiao_title)
    val zaizaoLabel = stringResource(R.string.zaizao_title)
    val translateLabel = stringResource(R.string.translate)
    val currentOnTuiqiao by rememberUpdatedState(onTuiqiao)
    val currentOnZaizao by rememberUpdatedState(onZaizao)
    val currentOnTranslate by rememberUpdatedState(if (locked) null else onTranslate)
    val currentQubagu by rememberUpdatedState(qubagu)
    val currentLockMenu by rememberUpdatedState(lockMenu)
    val currentReadOnlyTap by rememberUpdatedState(onReadOnlyTap)
    val lockedBars by rememberUpdatedState(lockedRanges)
    val lockLabel = stringResource(R.string.book_lock_passage)
    val unlockLabel = stringResource(R.string.book_unlock_passage)
    // Half the default top/bottom padding: the toolbar and the status bar already frame the text.
    val contentPadding = TextFieldDefaults.contentPaddingWithoutLabel(top = 8.dp, bottom = 8.dp)
    val layoutDirection = LocalLayoutDirection.current
    val verticalPaddingPx = with(density) { (contentPadding.calculateTopPadding() + contentPadding.calculateBottomPadding()).toPx() }
    val openLink: (String) -> Unit = { url ->
        safeWorkspaceMarkdownUrl(url)?.let { safe ->
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(safe))) }
        }
    }
    // The toolbar and find bar go above the text, or below it next to the keyboard (closest to the thumb).
    val controlsAtBottom = LocalSettings.current.displaySetting.workspaceEditorToolbarAtBottom
    val formatting: @Composable () -> Unit = {
        if (showToolbar) {
            if (!readOnly) WorkspaceEditorToolbar(
                state,
                WorkspaceEditorToolbarActions(
                    markdown = markdown,
                    formatKind = formatKind,
                    onTuiqiao = onTuiqiao,
                    onZaizao = onZaizao,
                    onTranslate = onTranslate?.let { translate ->
                        {
                            // The source field retains its old selection while a table cell has focus.
                            if (liveTables.any { it.focusedCell != null || it.requestingCellFocus }) {
                                toaster?.show(resources.getString(R.string.workspace_translate_select), type = ToastType.Info)
                            } else translate()
                        }
                    },
                    onFind = ::openFind,
                    qubagu = qubagu,
                    onBeats = onBeats,
                    onHistory = onHistory,
                    onBeforeAction = ::flushPendingTableEdits,
                    onHistoryStep = onHistoryStep,
                    hasPendingEdits = effectiveFlushController.hasPendingEdits,
                ),
                onEdited = ::syncAfterCommand,
            ) else if (chapterLocked) WorkspaceEditorToolbar(
                state,
                WorkspaceEditorToolbarActions(
                    markdown = markdown,
                    formatKind = null,
                    onFind = ::openFind,
                    onHistory = onHistory,
                    readOnly = true,
                    onBeforeAction = ::flushPendingTableEdits,
                ),
            )
        }
    }
    val toolbar: @Composable () -> Unit = {
        if (fileActions == null) formatting()
        else Row(Modifier.fillMaxWidth().composerSurface(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { formatting() }
            fileActions()
        }
    }
    val findBar: @Composable () -> Unit = {
        if (find.open) WorkspaceEditorFindBar(
            find,
            canReplace = !locked,
            onPrevious = { step(-1) },
            onNext = { step(1) },
            onReplace = ::replaceCurrent,
            onReplaceAll = ::replaceAll,
            lock = findLock,
        )
    }
    Column(modifier) {
        if (!controlsAtBottom) {
            toolbar()
            findBar()
        }
        if (markdown && (oversized || highlight.analysis?.plainFallback == true)) {
            Text(stringResource(R.string.workspace_editor_plain_fallback), style = MaterialTheme.typography.labelSmall)
        }
        ReadingSurface(scene, Modifier.fillMaxWidth().weight(1f), onViewport = onViewport) {
            val paper = LocalReadingColors.current
            val colors = MaterialTheme.colorScheme
            val textStyle = rememberWorkspaceEditorTextStyle(MaterialTheme.typography.bodySmall)
            val palette = WorkspaceMarkdownPalette(
                marker = colors.tertiary,
                link = colors.primary,
                quote = paper?.quote ?: colors.onSurfaceVariant,
                code = colors.surfaceContainerHighest,
                tableHeader = colors.secondaryContainer,
                quoted = workspaceQuotedTextColor(),
                selection = paper?.let { SpanStyle(background = it.select, color = it.selectedInk) },
            )
            highlight.markdown = markdown
            highlight.qubaguActive = qubaguActive
            highlight.outerFocused = outerFocused
            highlight.density = density
            highlight.palette = palette
            highlight.headingSizes = headingSizes
            highlight.match = SpanStyle(
                background = colors.tertiaryContainer,
                color = paper?.selectedInk ?: Color.Unspecified,
            )
            highlight.currentMatch = SpanStyle(background = colors.tertiary, color = colors.onTertiary)
            highlight.qubagu = qubagu?.marks.orEmpty()
            highlight.qubaguPending = SpanStyle(
                background = colors.errorContainer,
                color = if (paper == null) Color.Unspecified else colors.onErrorContainer,
            )
            highlight.qubaguPendingAlt = if (paper == null) {
                SpanStyle(background = colors.errorContainer.copy(alpha = 0.45f))
            } else {
                val tint = lerp(paper.bg, colors.errorContainer, .5f)
                SpanStyle(background = tint, color = paper.ink.readableOn(tint))
            }
            highlight.qubaguApplied = SpanStyle(textDecoration = TextDecoration.Underline, color = colors.primary)
            highlight.baseSize = textStyle.fontSize
            val lockBarColor = paper?.link ?: colors.primary.copy(alpha = 0.55f)
            val ruleLineColor = paper?.caret ?: colors.outlineVariant
            val boxColors = workspacePairBoxColors()
            val pageColor = if (paper != null || fileActions != null || onQuote != null) Color.Transparent else Color.Unspecified
            TextField(
                state = state,
                placeholder = placeholder,
                modifier = Modifier
                    .fillMaxSize()
                    .focusRequester(outerFocusRequester)
                    .onFocusChanged { focusState ->
                        outerFocused = focusState.isFocused
                        if (focusState.isFocused && liveTables.none { it.requestingCellFocus }) {
                            flushPendingTableEdits()
                            for (slot in liveTables) slot.focusedCell = null
                        }
                    }
                    .onSizeChanged { size ->
                        layout.viewportHeight = size.height - verticalPaddingPx
                    }
                    .pointerInput(qubaguActive) {
                        // 八股 marks: a tap (not a drag or long press) on a marked sentence opens it. Watched on the Initial
                        // pass without consuming, so the read-only field still places the caret and selects as usual.
                        if (!qubaguActive) return@pointerInput
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                waitForUpOrCancellation(PointerEventPass.Initial)
                            } ?: return@awaitEachGesture
                            if ((up.position - down.position).getDistance() > viewConfiguration.touchSlop) return@awaitEachGesture
                            val result = layout.result ?: return@awaitEachGesture
                            val marks = currentQubagu ?: return@awaitEachGesture
                            val position = Offset(
                                up.position.x - contentPadding.calculateLeftPadding(layoutDirection).toPx(),
                                up.position.y - contentPadding.calculateTopPadding().toPx() + scroll.value,
                            )
                            WorkspaceQubaguMarks(marks.marks).indexAt(result.getOffsetForPosition(position))?.let(marks.onOpen)
                        }
                    }
                    .pointerInput(onReadOnlyTap != null) {
                        if (onReadOnlyTap == null) return@pointerInput
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                waitForUpOrCancellation(PointerEventPass.Initial)
                            } ?: return@awaitEachGesture
                            if ((up.position - down.position).getDistance() <= viewConfiguration.touchSlop) currentReadOnlyTap?.invoke()
                        }
                    }
                    .drawWithContent {
                        drawContent()
                        val currentAnalysis = highlight.analysis
                        val textLayout = layout.result
                        val top = contentPadding.calculateTopPadding().toPx()
                        val bottom = size.height - contentPadding.calculateBottomPadding().toPx()
                        val left = contentPadding.calculateLeftPadding(layoutDirection).toPx()
                        val right = size.width - contentPadding.calculateRightPadding(layoutDirection).toPx()
                        if (markdown && currentAnalysis != null && !currentAnalysis.plainFallback && textLayout != null) {
                            val currentText = textLayout.layoutInput.text
                            val rules = highlight.rebasedRules(currentAnalysis, currentText)
                            if (rules.isNotEmpty()) {
                                val sel = state.selection
                                clipRect(0f, top, size.width, bottom) {
                                    for (rule in rules) {
                                        if (rule.first >= currentText.length) continue
                                        if (outerFocused && sel.min <= rule.last + 1 && sel.max >= rule.first) continue
                                        val line = textLayout.getLineForOffset(rule.first)
                                        val y = (textLayout.getLineTop(line) + textLayout.getLineBottom(line)) / 2f + top - scroll.value
                                        drawLine(ruleLineColor, Offset(left, y), Offset(right, y), strokeWidth = 1.dp.toPx())
                                    }
                                }
                            }
                        }
                        // 先读锁定范围（快照状态），再取排版：第一帧排版还没出来时也要订阅范围的变化，不然竖条一直画不出来
                        val bars = lockedBars
                        if (textLayout != null && bars.isNotEmpty()) {
                            // 段落锁：左边距里一条 3dp 竖条（不用底色，免得和选区、查找、八股的底色混淆）
                            val width = 3.dp.toPx()
                            val length = textLayout.layoutInput.text.length
                            clipRect(0f, top, size.width, bottom) {
                                for (range in bars) {
                                    if (range.isEmpty() || range.first >= length) continue
                                    val first = textLayout.getLineForOffset(range.first)
                                    val last = textLayout.getLineForOffset(range.last.coerceAtMost(length - 1).coerceAtLeast(range.first))
                                    val y0 = textLayout.getLineTop(first) + top - scroll.value
                                    val y1 = textLayout.getLineBottom(last) + top - scroll.value
                                    drawRect(lockBarColor, Offset(left / 2 - width / 2, y0), Size(width, y1 - y0))
                                }
                            }
                        }
                        val box = pairs.boxes.lastOrNull()
                        if (box != null && textLayout != null) {
                            clipRect(left, top, right, bottom) {
                                translate(left, top - scroll.value) {
                                    drawPairBox(textLayout, box, boxColors, textStyle.fontSize.toPx())
                                }
                            }
                        }
                    }
                    .workspaceQuote(state, onQuote)
                    .appendTextContextMenuComponents {
                        val tuiqiao = currentOnTuiqiao
                        val zaizao = currentOnZaizao
                        val sel = state.selection
                        // 定稿锁：选区碰到锁定段落只给“解锁段落”，否则给“锁定段落”（八股开着时也可以用）
                        currentLockMenu?.takeIf { !sel.collapsed }?.let { menu ->
                            separator()
                            if (menu.touches(sel.min, sel.max)) item(key = UnlockMenuKey, label = unlockLabel) {
                                latestFlush()
                                val nowSel = state.selection
                                menu.onUnlock(nowSel.min, nowSel.max)
                                close()
                            } else item(key = LockMenuKey, label = lockLabel) {
                                latestFlush()
                                val nowSel = state.selection
                                menu.onLock(nowSel.min, nowSel.max)
                                close()
                            }
                        }
                        if (sel.collapsed || currentQubagu?.active == true ||
                            (tuiqiao == null && zaizao == null && currentOnTranslate == null)
                        ) return@appendTextContextMenuComponents
                        separator()
                        if (tuiqiao != null) item(key = TuiqiaoMenuKey, label = tuiqiaoLabel) {
                            latestFlush()
                            val nowSel = state.selection
                            tuiqiao(nowSel.min, nowSel.max)
                            close()
                        }
                        if (zaizao != null) item(key = ZaizaoMenuKey, label = zaizaoLabel) {
                            latestFlush()
                            val nowSel = state.selection
                            zaizao(nowSel.min, nowSel.max)
                            close()
                        }
                        if (currentOnTranslate != null) item(key = TranslateMenuKey, label = translateLabel) {
                            latestFlush()
                            if (state.selection == sel) currentOnTranslate?.invoke()
                            close()
                        }
                    }
                    .onPreviewKeyEvent { event ->
                        if (readOnly || event.type != KeyEventType.KeyDown || !event.isCtrlPressed) return@onPreviewKeyEvent false
                        if (qubaguActive && event.key != Key.F) return@onPreviewKeyEvent false
                        when (event.key) {
                            Key.Z, Key.Y -> {
                                flushPendingTableEdits()
                                val redo = event.key == Key.Y || event.isShiftPressed
                                if (onHistoryStep != null) onHistoryStep(redo)
                                else if (redo) {
                                    if (state.undoState.canRedo) state.undoState.redo()
                                } else {
                                    if (state.undoState.canUndo) state.undoState.undo()
                                }
                                syncAfterCommand()
                                true
                            }
                            Key.F -> {
                                openFind()
                                true
                            }
                            else -> false
                        }
                    },
                readOnly = locked,
                lineLimits = TextFieldLineLimits.MultiLine(),
                inputTransformation = pairTransformation,
                outputTransformation = transformation,
                textStyle = textStyle,
                onTextLayout = { getResult ->
                    // This callback runs during measurement. Never subscribe measurement to its own result.
                    Snapshot.withoutReadObservation { layout.result = getResult() }
                },
                scrollState = scroll,
                contentPadding = contentPadding,
                // No focus/underline indicator: it drew a glowing line between the text and the status row.
                colors = TextFieldDefaults.colors(
                    cursorColor = paper?.caret ?: Color.Unspecified,
                    selectionColors = readingFieldSelectionColors(),
                    focusedPlaceholderColor = paper?.ink ?: Color.Unspecified,
                    unfocusedPlaceholderColor = paper?.ink ?: Color.Unspecified,
                    focusedContainerColor = pageColor,
                    unfocusedContainerColor = pageColor,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    disabledIndicatorColor = Color.Transparent,
                    errorIndicatorColor = Color.Transparent,
                ),
            )

            if (overlaidSlots.isNotEmpty()) {
                val topPad = contentPadding.calculateTopPadding()
                val bottomPad = contentPadding.calculateBottomPadding()
                val leftPad = contentPadding.calculateLeftPadding(layoutDirection)
                val rightPad = contentPadding.calculateRightPadding(layoutDirection)
                val reverseScroll = ScrollableDefaults.reverseDirection(layoutDirection, Orientation.Vertical, false)
                val fling = ScrollableDefaults.flingBehavior()
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(start = leftPad, end = rightPad, top = topPad, bottom = bottomPad)
                        .clipToBounds()
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown && event.isCtrlPressed && event.key == Key.F) {
                                openFind()
                                true
                            } else false
                        },
                ) {
                    for (slot in overlaidSlots) {
                        key(slot.id) {
                            val slotLocked = locked || lockedRanges.any { slot.start <= it.last && it.first < slot.endExclusive }
                            val indentCols = slot.lineIndent.sumOf { if (it == '\t') 4 else 1 }
                            val indentPad = if (indentCols > 0) {
                                with(density) { (textStyle.fontSize.toPx() * 0.5f * indentCols).toDp().coerceAtMost(72.dp) }
                            } else 0.dp
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .offset {
                                        val currentLayout = layout.result
                                        val layoutText = currentLayout?.layoutInput?.text
                                        val resolved = if (layoutText != null) tableCoord.effectiveRange(slot, layoutText) else null
                                        if (currentLayout == null || layoutText == null || resolved == null || resolved.first !in 0 until layoutText.length) {
                                            IntOffset(0, -100_000)
                                        } else {
                                            val firstLine = currentLayout.getLineForOffset(resolved.first)
                                            IntOffset(0, (currentLayout.getLineTop(firstLine) - scroll.value).roundToInt())
                                        }
                                    }
                                    .scrollable(
                                        state = scroll,
                                        orientation = Orientation.Vertical,
                                        reverseDirection = reverseScroll,
                                        flingBehavior = fling,
                                    )
                                    .onSizeChanged { slot.updateMeasuredHeight(it.height) }
                                    .padding(start = indentPad, top = 4.dp, bottom = 4.dp),
                            ) {
                                WorkspaceEditableTable(
                                    table = slot.table,
                                    externalRevision = slot.externalRevision,
                                    palette = if (paper == null) palette.copy(quoted = Color.Unspecified) else palette,
                                    textStyle = textStyle,
                                    readOnly = slotLocked,
                                    focusedCell = slot.focusedCell,
                                    onFocusCell = { target ->
                                        flushPendingTableEdits()
                                        if (target != null) {
                                            position?.placed = false
                                            for (other in liveTables) if (other !== slot) {
                                                other.focusedCell = null
                                                other.requestingCellFocus = false
                                            }
                                            slot.requestingCellFocus = true
                                        } else {
                                            slot.requestingCellFocus = false
                                        }
                                        slot.focusedCell = target
                                    },
                                    onCellFocusAcquired = { slot.requestingCellFocus = false },
                                    onEditCell = { r, c, text ->
                                        tableCoord.onCellEdited(slot, r, c, text)
                                    },
                                    onAddRow = { afterRow ->
                                        flushPendingTableEdits()
                                        val updated = WorkspaceMarkdownTables.insertRow(slot.table, afterRow)
                                        val targetCol = slot.focusedCell?.second ?: 0
                                        tableCoord.applyStructuralEdit(slot, updated)
                                        slot.requestingCellFocus = true
                                        slot.focusedCell = (afterRow + 1).coerceIn(0, updated.rows.lastIndex) to targetCol
                                    },
                                    onRemoveRow = { row ->
                                        flushPendingTableEdits()
                                        val updated = WorkspaceMarkdownTables.deleteRow(slot.table, row)
                                        val targetCol = slot.focusedCell?.second ?: 0
                                        tableCoord.applyStructuralEdit(slot, updated)
                                        slot.requestingCellFocus = true
                                        slot.focusedCell = row.coerceAtMost(updated.rows.lastIndex) to targetCol
                                    },
                                    onAddCol = { afterCol ->
                                        flushPendingTableEdits()
                                        val updated = WorkspaceMarkdownTables.insertColumn(slot.table, afterCol)
                                        val targetRow = slot.focusedCell?.first ?: -1
                                        tableCoord.applyStructuralEdit(slot, updated)
                                        slot.requestingCellFocus = true
                                        slot.focusedCell = targetRow to (afterCol + 1).coerceIn(0, updated.columnCount - 1)
                                    },
                                    onRemoveCol = { col ->
                                        flushPendingTableEdits()
                                        val updated = WorkspaceMarkdownTables.deleteColumn(slot.table, col)
                                        val targetRow = slot.focusedCell?.first ?: -1
                                        tableCoord.applyStructuralEdit(slot, updated)
                                        slot.requestingCellFocus = true
                                        slot.focusedCell = targetRow to col.coerceAtMost(updated.columnCount - 1)
                                    },
                                    onSwitchToRaw = {
                                        flushPendingTableEdits()
                                        slot.requestingCellFocus = false
                                        slot.focusedCell = null
                                        val caret = (slot.start + slot.lineIndent.length + 2).coerceAtMost(slot.endExclusive)
                                        state.edit { this.selection = TextRange(caret) }
                                        slot.rawMode = true
                                        outerFocusRequester.requestFocus()
                                    },
                                    onLink = openLink,
                                    onFlush = ::flushPendingTableEdits,
                                    onQuote = onQuote,
                                )
                            }
                        }
                    }
                }
            }
        }
        if (controlsAtBottom) {
            findBar()
            toolbar()
        }
    }
}

private const val MAX_HIGHLIGHTED_MATCHES = 1_000

/** The open fill boxes (outermost first; only the innermost is drawn) and whether pairing is on. */
internal class WorkspacePairBoxState {
    var boxes by mutableStateOf<List<WorkspacePairBox>>(emptyList())
    @Volatile var enabled = true
    fun clear() {
        if (boxes.isNotEmpty()) boxes = emptyList()
    }
}

/** The text field's latest layout and visible height, for scrolling to a match and drawing the fill box. */
private class WorkspaceEditorLayout {
    var result by mutableStateOf<TextLayoutResult?>(null)
    var viewportHeight by mutableFloatStateOf(0f)

    suspend fun scrollIntoView(scroll: ScrollState, offset: Int) {
        val result = this.result ?: return
        if (offset > result.layoutInput.text.length) return
        val line = result.getLineForOffset(offset)
        val top = result.getLineTop(line)
        val bottom = result.getLineBottom(line)
        if (viewportHeight <= 0f || top >= scroll.value && bottom <= scroll.value + viewportHeight) return
        scroll.animateScrollTo((top - viewportHeight / 3f).roundToInt().coerceIn(0, scroll.maxValue))
    }
}

internal data class WorkspacePairBoxColors(val stroke: Color, val fill: Color)

/** Dark blue outline over a light blue tint (user decision); a brighter outline on dark themes so it stays visible. */
@Composable
private fun workspacePairBoxColors(): WorkspacePairBoxColors {
    val paper = LocalReadingColors.current
    val dark = paper?.dark ?: (MaterialTheme.colorScheme.background.luminance() < 0.5f)
    val colors = if (dark) WorkspacePairBoxColors(Color(0xFF60A5FA), Color(0x661E3A8A))
        else WorkspacePairBoxColors(Color(0xFF1E3A8A), Color(0x241E40AF))
    return if (paper == null) colors else WorkspacePairBoxColors(
        colors.stroke.readableOn(paper.bg, 3.0),
        colors.fill.copy(alpha = .09f),
    )
}

/** The innermost box: one rounded rectangle per line it spans; an empty box is a narrow slot between the symbols. */
private fun DrawScope.drawPairBox(layout: TextLayoutResult, box: WorkspacePairBox, colors: WorkspacePairBoxColors, fontSize: Float) {
    val length = layout.layoutInput.text.length
    if (box.close > length || box.open >= box.close) return
    val start = box.open + 1
    val end = box.close
    val inset = 1.dp.toPx()
    val pad = 1.dp.toPx()
    val rects = if (start >= end) {
        // A slot on the caret, narrow enough to sit in the symbols' side bearings (wide in CJK fonts, slim for ASCII).
        val line = layout.getLineForOffset(end)
        val x = layout.getHorizontalPosition(end, usePrimaryDirection = true)
        val advance = minOf(layout.getBoundingBox(box.open).width, layout.getBoundingBox(box.close).width).takeIf { it > 0f } ?: fontSize
        val half = (advance * 0.2f).coerceIn(1.5.dp.toPx(), 3.dp.toPx())
        listOf(Rect(x - half, layout.getLineTop(line) + inset, x + half, layout.getLineBottom(line) - inset))
    } else {
        val firstLine = layout.getLineForOffset(start)
        val lastLine = layout.getLineForOffset(end - 1)
        (firstLine..lastLine).map { line ->
            val left = if (line == firstLine) layout.getBoundingBox(start).left else layout.getLineLeft(line)
            val right = if (line == lastLine) layout.getBoundingBox(end - 1).right else layout.getLineRight(line)
            Rect(left - pad, layout.getLineTop(line) + inset, maxOf(right, left) + pad, layout.getLineBottom(line) - inset)
        }
    }
    val radius = CornerRadius(4.dp.toPx())
    val stroke = Stroke(1.5.dp.toPx())
    for (rect in rects) {
        drawRoundRect(colors.fill, rect.topLeft, rect.size, radius)
        drawRoundRect(colors.stroke, rect.topLeft, rect.size, radius, style = stroke)
    }
}

private class MarkdownAnalysisBudgetExceeded : RuntimeException()

/** The selection menu's lock entry: whether the selection touches a locked passage, and lock / unlock it. */
internal class WorkspaceEditorLockMenu(
    val touches: (start: Int, end: Int) -> Boolean,
    val onLock: (start: Int, end: Int) -> Unit,
    val onUnlock: (start: Int, end: Int) -> Unit,
)

private object LockMenuKey

private object UnlockMenuKey
