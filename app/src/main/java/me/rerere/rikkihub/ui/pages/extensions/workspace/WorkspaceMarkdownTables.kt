package me.rerere.rikkihub.ui.pages.extensions.workspace

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.ClickableText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import me.rerere.rikkihub.R
import kotlin.math.max
import kotlin.math.roundToInt
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import me.rerere.rikkihub.ui.theme.LocalReadingColors
import androidx.compose.ui.text.SpanStyle
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.runtime.CompositionLocalProvider

internal enum class WorkspaceTableAlign { NONE, LEFT, CENTER, RIGHT }

/** One GFM table: raw cell sources (escapes and inline markup kept) normalized to the header width. */
internal data class WorkspaceMarkdownTable(
    val header: List<String>,
    val aligns: List<WorkspaceTableAlign>,
    val rows: List<List<String>>,
) {
    val columnCount: Int get() = header.size
}

/**
 * GFM pipe tables for live Markdown rendering and direct in-cell editing.
 * Pure functions over source text; table boundaries come from the GFM parser
 * (`WorkspaceMarkdownAnalysis.tables`), so fenced code never turns into a table.
 */
internal object WorkspaceMarkdownTables {
    const val MAX_CELLS = 5_000
    private val delimiterCell = Regex("^:?-+:?$")

    /** Splits one table row into trimmed raw cells: optional outer pipes, `\|` escapes, pipes inside code spans. */
    fun splitRow(line: String): List<String> {
        var text = line.trim()
        if (text.startsWith("|")) text = text.substring(1)
        if (text.endsWith("|") && !text.endsWith("\\|")) text = text.substring(0, text.length - 1)
        val cells = ArrayList<String>()
        val current = StringBuilder()
        var i = 0
        var codeTicks = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\\' && i + 1 < text.length -> { current.append(c).append(text[i + 1]); i += 2; continue }
                c == '`' -> {
                    var run = 0
                    while (i + run < text.length && text[i + run] == '`') run++
                    codeTicks = if (codeTicks == 0) run else if (codeTicks == run) 0 else codeTicks
                    current.append(text, i, i + run); i += run; continue
                }
                c == '|' && codeTicks == 0 -> { cells += current.toString().trim(); current.clear() }
                else -> current.append(c)
            }
            i++
        }
        cells += current.toString().trim()
        return cells
    }

    fun isDelimiterRow(line: String): Boolean {
        if ('-' !in line) return false
        val cells = splitRow(line)
        return cells.isNotEmpty() && cells.all { delimiterCell.matches(it.replace(" ", "")) }
    }

    fun alignOf(cell: String): WorkspaceTableAlign {
        val c = cell.replace(" ", "")
        val left = c.startsWith(":")
        val right = c.endsWith(":")
        return when {
            left && right -> WorkspaceTableAlign.CENTER
            right -> WorkspaceTableAlign.RIGHT
            left -> WorkspaceTableAlign.LEFT
            else -> WorkspaceTableAlign.NONE
        }
    }

    /** Parses the table in [text] (header, delimiter, body rows); null when it is not a GFM table. */
    fun parse(text: String): WorkspaceMarkdownTable? {
        val lines = text.lines().map { it.trimEnd('\r') }.filter { it.isNotBlank() }
        if (lines.size < 2 || !isDelimiterRow(lines[1])) return null
        val header = splitRow(lines[0])
        val columns = header.size
        if (splitRow(lines[1]).size != columns) return null
        if ((lines.size - 1).toLong() * columns > MAX_CELLS) return null
        fun fit(cells: List<String>) = List(columns) { cells.getOrElse(it) { "" } }
        return WorkspaceMarkdownTable(
            header = header,
            aligns = fit(splitRow(lines[1])).map(::alignOf),
            rows = lines.drop(2).map { fit(splitRow(it)) },
        )
    }

    /** Monospace display width: East Asian wide/fullwidth characters and emoji count as 2. */
    fun displayWidth(text: String): Int {
        var width = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            width += if (isWide(cp)) 2 else if (Character.getType(cp) == Character.NON_SPACING_MARK.toInt()) 0 else 1
            i += Character.charCount(cp)
        }
        return width
    }

    private fun isWide(cp: Int): Boolean =
        cp in 0x1100..0x115F || cp in 0x2E80..0x303E || cp in 0x3041..0x33FF || cp in 0x3400..0x4DBF ||
            cp in 0x4E00..0x9FFF || cp in 0xA000..0xA4CF || cp in 0xAC00..0xD7A3 || cp in 0xF900..0xFAFF ||
            cp in 0xFE30..0xFE4F || cp in 0xFF00..0xFF60 || cp in 0xFFE0..0xFFE6 || cp in 0x1F300..0x1F64F ||
            cp in 0x1F900..0x1F9FF || cp in 0x20000..0x3FFFD

    /** Re-renders [table] with every column padded to the same display width (Markor / Advanced Tables). */
    fun format(table: WorkspaceMarkdownTable, newline: String = "\n", indent: String = ""): String {
        val widths = IntArray(table.columnCount) { col ->
            maxOf(3, displayWidth(table.header[col]), table.rows.maxOfOrNull { displayWidth(it[col]) } ?: 0)
        }
        fun pad(cell: String, col: Int): String {
            val gap = widths[col] - displayWidth(cell)
            return when (table.aligns[col]) {
                WorkspaceTableAlign.RIGHT -> " ".repeat(gap) + cell
                WorkspaceTableAlign.CENTER -> " ".repeat(gap / 2) + cell + " ".repeat(gap - gap / 2)
                else -> cell + " ".repeat(gap)
            }
        }
        fun row(cells: List<String>) = indent + cells.indices.joinToString(" | ", "| ", " |") { pad(cells[it], it) }
        val delimiter = indent + table.aligns.indices.joinToString(" | ", "| ", " |") { col ->
            val w = widths[col]
            when (table.aligns[col]) {
                WorkspaceTableAlign.NONE -> "-".repeat(w)
                WorkspaceTableAlign.LEFT -> ":" + "-".repeat(w - 1)
                WorkspaceTableAlign.RIGHT -> "-".repeat(w - 1) + ":"
                WorkspaceTableAlign.CENTER -> ":" + "-".repeat(w - 2) + ":"
            }
        }
        return (listOf(row(table.header), delimiter) + table.rows.map(::row)).joinToString(newline)
    }

    /** Unescapes `\|` outside backtick code spans for editing inside a table cell box. */
    fun unescapeCell(raw: String): String {
        val out = StringBuilder(raw.length)
        var i = 0
        var codeTicks = 0
        while (i < raw.length) {
            val c = raw[i]
            when {
                c == '`' -> {
                    var run = 0
                    while (i + run < raw.length && raw[i + run] == '`') run++
                    codeTicks = if (codeTicks == 0) run else if (codeTicks == run) 0 else codeTicks
                    out.append(raw, i, i + run)
                    i += run
                    continue
                }
                codeTicks == 0 && c == '\\' && i + 1 < raw.length && raw[i + 1] == '|' -> {
                    out.append('|')
                    i += 2
                    continue
                }
                else -> out.append(c)
            }
            i++
        }
        return out.toString()
    }

    /** Normalizes line breaks to spaces and escapes bare `|` outside backticks back into GFM cell syntax. */
    fun escapeCell(edited: String): String {
        val singleLine = edited.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ')
        val out = StringBuilder(singleLine.length + 4)
        var i = 0
        var codeTicks = 0
        while (i < singleLine.length) {
            val c = singleLine[i]
            when {
                c == '`' -> {
                    var run = 0
                    while (i + run < singleLine.length && singleLine[i + run] == '`') run++
                    codeTicks = if (codeTicks == 0) run else if (codeTicks == run) 0 else codeTicks
                    out.append(singleLine, i, i + run)
                    i += run
                    continue
                }
                codeTicks == 0 && c == '\\' && i + 1 < singleLine.length && singleLine[i + 1] == '|' -> {
                    out.append("\\|")
                    i += 2
                    continue
                }
                codeTicks == 0 && c == '|' -> out.append("\\|")
                else -> out.append(c)
            }
            i++
        }
        return out.toString()
    }

    fun cellRaw(table: WorkspaceMarkdownTable, row: Int, col: Int): String =
        if (row < 0) table.header.getOrElse(col) { "" } else table.rows.getOrNull(row)?.getOrElse(col) { "" }.orEmpty()

    fun updateCell(table: WorkspaceMarkdownTable, row: Int, col: Int, editedText: String): WorkspaceMarkdownTable {
        val escaped = escapeCell(editedText).trim()
        if (col !in 0 until table.columnCount) return table
        return if (row < 0) {
            table.copy(header = table.header.mapIndexed { idx, old -> if (idx == col) escaped else old })
        } else if (row in table.rows.indices) {
            table.copy(rows = table.rows.mapIndexed { r, cells ->
                if (r == row) cells.mapIndexed { c, old -> if (c == col) escaped else old } else cells
            })
        } else table
    }

    fun insertRow(table: WorkspaceMarkdownTable, afterRow: Int): WorkspaceMarkdownTable {
        val blank = List(table.columnCount) { "" }
        val target = (afterRow + 1).coerceIn(0, table.rows.size)
        return table.copy(rows = table.rows.toMutableList().apply { add(target, blank) })
    }

    fun deleteRow(table: WorkspaceMarkdownTable, row: Int): WorkspaceMarkdownTable {
        if (table.rows.size <= 1 || row !in table.rows.indices) return table
        return table.copy(rows = table.rows.filterIndexed { i, _ -> i != row })
    }

    fun insertColumn(table: WorkspaceMarkdownTable, afterCol: Int): WorkspaceMarkdownTable {
        val target = (afterCol + 1).coerceIn(0, table.columnCount)
        return table.copy(
            header = table.header.toMutableList().apply { add(target, "") },
            aligns = table.aligns.toMutableList().apply { add(target, WorkspaceTableAlign.NONE) },
            rows = table.rows.map { it.toMutableList().apply { add(target, "") } },
        )
    }

    fun deleteColumn(table: WorkspaceMarkdownTable, col: Int): WorkspaceMarkdownTable {
        if (table.columnCount <= 1 || col !in 0 until table.columnCount) return table
        return table.copy(
            header = table.header.filterIndexed { i, _ -> i != col },
            aligns = table.aligns.filterIndexed { i, _ -> i != col },
            rows = table.rows.map { row -> row.filterIndexed { i, _ -> i != col } },
        )
    }

    fun trimTableEnd(source: CharSequence, endExclusive: Int): Int {
        var end = endExclusive.coerceIn(0, source.length)
        while (end > 0 && (source[end - 1] == '\n' || source[end - 1] == '\r')) end--
        return end
    }

    /**
     * Resolves the column-0 line start and horizontal indent (`' '` / `'\t'`) for a GFM table
     * starting at [rawStart]. Returns null if non-indent text precedes [rawStart] on that line.
     */
    fun extractLeadingLineIndent(source: CharSequence, rawStart: Int, endExclusive: Int): Pair<Int, String>? {
        if (rawStart < 0 || endExclusive > source.length || rawStart >= endExclusive) return null
        val lineStart = if (rawStart == 0) 0 else {
            var p = rawStart - 1
            while (p >= 0 && source[p] != '\n') p--
            p + 1
        }
        for (i in lineStart until rawStart) {
            val c = source[i]
            if (c != ' ' && c != '\t') return null
        }
        var indentEnd = rawStart
        while (indentEnd < endExclusive && (source[indentEnd] == ' ' || source[indentEnd] == '\t')) {
            indentEnd++
        }
        return lineStart to source.subSequence(lineStart, indentEnd).toString()
    }

    /**
     * Line range `[start, end)` (end excludes the final line break) of the table containing
     * [offset]: a run of non-blank lines containing `|` whose second line is a delimiter row.
     */
    fun findTableAt(source: String, offset: Int): IntRange? {
        val lineStarts = ArrayList<Int>().apply {
            add(0)
            source.forEachIndexed { i, c -> if (c == '\n') add(i + 1) }
        }
        fun lineEnd(index: Int): Int {
            val next = lineStarts.getOrNull(index + 1) ?: return source.length
            return if (next >= 2 && source[next - 2] == '\r') next - 2 else next - 1
        }
        fun line(index: Int) = source.substring(lineStarts[index], lineEnd(index))
        fun isRow(index: Int) = index in lineStarts.indices && line(index).let { it.isNotBlank() && '|' in it }
        val current = lineStarts.indexOfLast { it <= offset.coerceIn(0, source.length) }
        if (!isRow(current)) return null
        var first = current
        while (isRow(first - 1)) first--
        var last = current
        while (isRow(last + 1)) last++
        if (last - first < 1 || !isDelimiterRow(line(first + 1))) return null
        return lineStarts[first] until lineEnd(last)
    }

    fun template(newline: String = "\n"): String = listOf(
        "| Column 1 | Column 2 | Column 3 |",
        "| -------- | -------- | -------- |",
        "|          |          |          |",
    ).joinToString(newline)

    private val cellStyles = setOf(
        WorkspaceMarkdownStyle.BOLD, WorkspaceMarkdownStyle.ITALIC, WorkspaceMarkdownStyle.STRIKE,
        WorkspaceMarkdownStyle.CODE, WorkspaceMarkdownStyle.LINK,
    )

    private const val CELL_RENDER_CACHE_MAX = 512
    private val cellRenderCacheLock = Any()
    private val cellRenderCache = object : LinkedHashMap<String, WorkspaceCellText>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, WorkspaceCellText>): Boolean =
            size > CELL_RENDER_CACHE_MAX
    }

    private fun isGuaranteedPlainCell(raw: String): Boolean {
        if (raw.isEmpty()) return true
        val first = raw[0]
        if (first == '#' || first == '>' || first == '-' || first == '+' || first == ' ' || first == '\t') return false
        var leadingDigits = first in '0'..'9'
        var hasOrderedMarker = false
        for (i in 0 until raw.length) {
            when (raw[i]) {
                '*', '_', '~', '`', '[', '\\', '<', '\n', '\r' -> return false
                '.', ')' -> if (leadingDigits && (i + 1 == raw.length || raw[i + 1] == ' ' || raw[i + 1] == '\t')) {
                    hasOrderedMarker = true
                }
            }
            if (leadingDigits && raw[i] !in '0'..'9') leadingDigits = false
        }
        return !hasOrderedMarker
    }

    /** Inline markdown of one cell with its markup hidden (`**b**` → bold "b", `[t](url)` → link "t", `\|` → "|"). */
    fun renderCell(raw: String): WorkspaceCellText {
        if (isGuaranteedPlainCell(raw)) return WorkspaceCellText(raw, emptyList(), emptyList())
        if (raw.length <= 2_000) {
            synchronized(cellRenderCacheLock) { cellRenderCache[raw] }?.let { return it }
        }
        val computed = computeRenderedCell(raw)
        if (raw.length <= 2_000) {
            synchronized(cellRenderCacheLock) { cellRenderCache[raw] = computed }
        }
        return computed
    }

    private fun computeRenderedCell(raw: String): WorkspaceCellText {
        val analysis = WorkspaceMarkdownAnalyzer.analyze(raw)
        val hidden = BooleanArray(raw.length)
        val code = analysis.spans.filter { it.style == WorkspaceMarkdownStyle.CODE }
        fun inCode(i: Int) = code.any { i in it.start until it.end }
        if (!analysis.plainFallback) {
            analysis.spans.filter { it.style == WorkspaceMarkdownStyle.MARKER }.forEach { span ->
                for (i in span.start until span.end) if (!inCode(i) || raw[i] == '`') hidden[i] = true
            }
            analysis.spans.filter { it.style == WorkspaceMarkdownStyle.LINK && raw.getOrNull(it.start) == '[' }.forEach { span ->
                val close = raw.indexOf("](", span.start)
                if (close in span.start until span.end) {
                    hidden[span.start] = true
                    for (i in close until span.end) hidden[i] = true
                }
            }
        }
        raw.forEachIndexed { i, c ->
            val next = raw.getOrNull(i + 1) ?: return@forEachIndexed
            val escapes = next == '|' || (next.code in 0x21..0x7E && !next.isLetterOrDigit() && !inCode(i))
            if (c == '\\' && escapes && !hidden[i]) hidden[i] = true
        }
        val map = IntArray(raw.length + 1)
        val out = StringBuilder()
        raw.forEachIndexed { i, c ->
            map[i] = out.length
            if (!hidden[i]) out.append(c)
        }
        map[raw.length] = out.length
        val spans = analysis.spans.filter { it.style in cellStyles }
            .map { it.copy(start = map[it.start], end = map[it.end]) }
            .filter { it.start < it.end }
        val links = analysis.links.map { it.copy(start = map[it.start], end = map[it.end]) }.filter { it.start < it.end }
        return WorkspaceCellText(out.toString(), spans, links)
    }
}

/** A table cell ready for display: markup characters removed, styles/links in display offsets. */
internal data class WorkspaceCellText(
    val text: String,
    val spans: List<WorkspaceMarkdownSpan>,
    val links: List<WorkspaceMarkdownLink>,
)

private const val TABLE_LINK_TAG = "workspace-safe-link"

private fun buildCellAnnotatedString(cell: WorkspaceCellText, palette: WorkspaceMarkdownPalette): AnnotatedString {
    val builder = AnnotatedString.Builder(cell.text)
    cell.spans.forEach { builder.addStyle(workspaceMarkdownSpanStyle(it, palette, false, TextUnit.Unspecified), it.start, it.end) }
    if (palette.quoted.isSpecified) {
        workspaceQuotedSpans(cell.text, cell.spans).forEach {
            builder.addStyle(SpanStyle(color = palette.quoted), it.start, it.end)
        }
    }
    cell.links.forEach { builder.addStringAnnotation(TABLE_LINK_TAG, it.url, it.start, it.end) }
    return builder.toAnnotatedString()
}

private data class CellIntrinsicKey(val raw: String, val header: Boolean)

private class EditableGridMetrics {
    var colWidths = IntArray(0)
    var rowHeights = IntArray(0)
    val intrinsicWidths = HashMap<CellIntrinsicKey, Int>()
}

@Composable
internal fun WorkspaceEditableTable(
    table: WorkspaceMarkdownTable,
    /** [LiveTableSlot.externalRevision]: a focused cell takes its text from [table] again when it changes. */
    externalRevision: Int,
    palette: WorkspaceMarkdownPalette,
    textStyle: TextStyle,
    readOnly: Boolean,
    focusedCell: Pair<Int, Int>?,
    onFocusCell: (Pair<Int, Int>?) -> Unit,
    onCellFocusAcquired: () -> Unit,
    onEditCell: (row: Int, col: Int, editedText: String) -> Unit,
    onAddRow: (afterRow: Int) -> Unit,
    onRemoveRow: (row: Int) -> Unit,
    onAddCol: (afterCol: Int) -> Unit,
    onRemoveCol: (col: Int) -> Unit,
    onSwitchToRaw: () -> Unit,
    onLink: (String) -> Unit,
    onFlush: () -> Unit = {},
    modifier: Modifier = Modifier,
    onQuote: ((String) -> Unit)? = null,
) {
    fun boxAlign(column: Int) = when (table.aligns.getOrNull(column)) {
        WorkspaceTableAlign.CENTER -> Alignment.Center
        WorkspaceTableAlign.RIGHT -> Alignment.CenterEnd
        else -> Alignment.CenterStart
    }
    fun textAlign(column: Int) = when (table.aligns.getOrNull(column)) {
        WorkspaceTableAlign.CENTER -> TextAlign.Center
        WorkspaceTableAlign.RIGHT -> TextAlign.End
        else -> TextAlign.Start
    }
    val columns = table.columnCount
    val rowCount = table.rows.size
    val totalRows = rowCount + 1
    val shape = MaterialTheme.shapes.small
    val outlineColor = MaterialTheme.colorScheme.outlineVariant
    val headerBg = MaterialTheme.colorScheme.secondaryContainer
    val zebraBg = MaterialTheme.colorScheme.surfaceContainer
    val focusStrokeColor = LocalReadingColors.current?.caret ?: MaterialTheme.colorScheme.primary
    val hScroll = rememberScrollState()
    val textMeasurer = rememberTextMeasurer()
    val measureStyle = remember(textStyle) { textStyle.copy(color = Color.Unspecified) }
    val metrics = remember(measureStyle, LocalDensity.current) { EditableGridMetrics() }
    val headerMeasureStyle = remember(measureStyle) { measureStyle.copy(fontWeight = FontWeight.Bold) }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (focusedCell != null && !readOnly) {
            val (focusRow, focusCol) = focusedCell
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TableMiniAction(stringResource(R.string.workspace_table_add_row)) { onAddRow(focusRow) }
                TableMiniAction(
                    label = stringResource(R.string.workspace_table_remove_row),
                    enabled = focusRow >= 0 && table.rows.size > 1,
                ) { onRemoveRow(focusRow) }
                TableMiniAction(stringResource(R.string.workspace_table_add_col)) { onAddCol(focusCol) }
                TableMiniAction(
                    label = stringResource(R.string.workspace_table_remove_col),
                    enabled = table.columnCount > 1,
                ) { onRemoveCol(focusCol) }
                TableMiniAction(stringResource(R.string.workspace_editor_source), onClick = onSwitchToRaw)
            }
        }
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .border(1.dp, outlineColor, shape),
        ) {
            val viewportMaxWidth = constraints.maxWidth
            Box(modifier = Modifier.horizontalScroll(hScroll)) {
                Layout(
                    content = {
                        for (col in 0 until columns) {
                            key(-1, col) {
                                TableCellSlot(
                                    raw = WorkspaceMarkdownTables.cellRaw(table, -1, col),
                                    externalRevision = externalRevision,
                                    style = textStyle.copy(fontWeight = FontWeight.Bold, textAlign = textAlign(col)),
                                    alignment = boxAlign(col),
                                    palette = palette,
                                    readOnly = readOnly,
                                    focused = !readOnly && focusedCell == (-1 to col),
                                    onRequestFocus = { onFocusCell(-1 to col) },
                                    onFocusAcquired = onCellFocusAcquired,
                                    onLostFocus = { if (focusedCell == (-1 to col)) onFocusCell(null) },
                                    onEdit = { onEditCell(-1, col, it) },
                                    onEnter = {
                                        if (table.rows.isNotEmpty()) onFocusCell(0 to col) else onAddRow(-1)
                                    },
                                    onQuote = onQuote,
                                    onFlush = onFlush,
                                    onLink = onLink,
                                )
                            }
                        }
                        for (row in 0 until rowCount) {
                            for (col in 0 until columns) {
                                key(row, col) {
                                    TableCellSlot(
                                        raw = WorkspaceMarkdownTables.cellRaw(table, row, col),
                                        externalRevision = externalRevision,
                                        style = textStyle.copy(textAlign = textAlign(col)),
                                        alignment = boxAlign(col),
                                        palette = palette,
                                        readOnly = readOnly,
                                        focused = !readOnly && focusedCell == (row to col),
                                        onRequestFocus = { onFocusCell(row to col) },
                                        onFocusAcquired = onCellFocusAcquired,
                                        onLostFocus = { if (focusedCell == (row to col)) onFocusCell(null) },
                                        onEdit = { onEditCell(row, col, it) },
                                        onEnter = {
                                            if (row + 1 < table.rows.size) onFocusCell((row + 1) to col) else onAddRow(row)
                                        },
                                        onQuote = onQuote,
                                        onFlush = onFlush,
                                        onLink = onLink,
                                    )
                                }
                            }
                        }
                    },
                    modifier = Modifier.drawWithContent {
                        val cw = metrics.colWidths
                        val rh = metrics.rowHeights
                        if (cw.isNotEmpty() && rh.isNotEmpty()) {
                            val totalW = size.width
                            val totalH = size.height
                            drawRect(headerBg, Offset.Zero, Size(totalW, rh[0].toFloat()))
                            var yAcc = rh[0].toFloat()
                            for (r in 1 until rh.size) {
                                val h = rh[r].toFloat()
                                if (r % 2 == 0) {
                                    drawRect(zebraBg, Offset(0f, yAcc), Size(totalW, h))
                                }
                                yAcc += h
                            }
                            val strokePx = 0.5.dp.toPx()
                            var rowY = 0f
                            for (r in 0 until rh.size - 1) {
                                rowY += rh[r]
                                drawLine(outlineColor, Offset(0f, rowY), Offset(totalW, rowY), strokeWidth = strokePx)
                            }
                            var colX = 0f
                            for (c in 0 until cw.size - 1) {
                                colX += cw[c]
                                drawLine(outlineColor, Offset(colX, 0f), Offset(colX, totalH), strokeWidth = strokePx)
                            }
                        }
                        drawContent()
                        val fc = focusedCell
                        if (fc != null && !readOnly) {
                            val rIdx = fc.first + 1
                            val cIdx = fc.second
                            if (rIdx in rh.indices && cIdx in cw.indices) {
                                val fx = (0 until cIdx).sumOf { cw[it] }.toFloat()
                                val fy = (0 until rIdx).sumOf { rh[it] }.toFloat()
                                val fw = cw[cIdx].toFloat()
                                val fh = rh[rIdx].toFloat()
                                val sPx = 1.5.dp.toPx()
                                drawRect(
                                    color = focusStrokeColor,
                                    topLeft = Offset(fx + sPx / 2f, fy + sPx / 2f),
                                    size = Size((fw - sPx).coerceAtLeast(0f), (fh - sPx).coerceAtLeast(0f)),
                                    style = Stroke(width = sPx),
                                )
                            }
                        }
                    },
                ) { measurables, _ ->
                    if (columns == 0 || measurables.size < totalRows * columns) {
                        metrics.colWidths = IntArray(0)
                        metrics.rowHeights = IntArray(0)
                        return@Layout layout(0, 0) {}
                    }
                    val cellHorizPadPx = 8.dp.roundToPx() * 2
                    val minReadableColPx = max(64.dp.roundToPx(), (textStyle.fontSize.toPx() * 4).roundToInt() + cellHorizPadPx)
                    val minRowPx = 34.dp.roundToPx()
                    val maxScrollColPx = max(240.dp.roundToPx(), minReadableColPx)
                    // Cap outliers and stop probing a column once its longest cell spans two screens.
                    val widthLimit = if (viewportMaxWidth == Constraints.Infinity) maxScrollColPx
                        else max(maxScrollColPx, viewportMaxWidth * 2)
                    val colWidths = IntArray(columns) { 48.dp.roundToPx() }
                    val intrinsicWidths = metrics.intrinsicWidths
                    if (intrinsicWidths.size > WorkspaceMarkdownTables.MAX_CELLS) intrinsicWidths.clear()
                    for (rIdx in 0 until totalRows) {
                        val modelRow = rIdx - 1
                        val isHeader = modelRow < 0
                        for (c in 0 until columns) {
                            if (colWidths[c] >= widthLimit) continue
                            val m = measurables[rIdx * columns + c]
                            val rawCell = WorkspaceMarkdownTables.cellRaw(table, modelRow, c)
                            val key = CellIntrinsicKey(rawCell, isHeader)
                            val isFocusedHere = !readOnly && focusedCell != null && focusedCell.first == modelRow && focusedCell.second == c
                            val natural = if (isFocusedHere) {
                                val liveText = WorkspaceMarkdownTables.unescapeCell(rawCell)
                                val cachedUnfocused = intrinsicWidths[key]
                                if (cachedUnfocused != null && liveText == WorkspaceMarkdownTables.renderCell(rawCell).text) {
                                    cachedUnfocused
                                } else {
                                    val measuredLive = textMeasurer.measure(
                                        text = AnnotatedString(liveText),
                                        style = if (isHeader) headerMeasureStyle else measureStyle,
                                        softWrap = false,
                                        maxLines = 1,
                                    ).size.width + cellHorizPadPx
                                    max(cachedUnfocused ?: 0, measuredLive)
                                }
                            } else {
                                intrinsicWidths.getOrPut(key) {
                                    m.maxIntrinsicWidth(Constraints.Infinity)
                                }
                            }
                            colWidths[c] = max(colWidths[c], natural.coerceAtMost(widthLimit))
                        }
                    }
                    val naturalTotal = colWidths.sum()
                    val minimumTotal = colWidths.sumOf { minOf(it, minReadableColPx) }
                    if (viewportMaxWidth == Constraints.Infinity || minimumTotal > viewportMaxWidth) {
                        for (c in colWidths.indices) colWidths[c] = minOf(colWidths[c], maxScrollColPx)
                    } else if (naturalTotal != viewportMaxWidth) {
                        // When wrapping, protect short labels and give the remaining space to longer
                        // columns in proportion to their unmet width. Short tables still fill the page.
                        val shrink = naturalTotal > viewportMaxWidth
                        val reserved = if (shrink) minimumTotal else 0
                        val available = viewportMaxWidth - reserved
                        val demand = naturalTotal - reserved
                        var cumulative = 0L
                        var allocated = 0
                        for (c in colWidths.indices) {
                            val base = if (shrink) minOf(colWidths[c], minReadableColPx) else 0
                            cumulative += colWidths[c] - base
                            val end = (available * cumulative / demand).toInt()
                            colWidths[c] = base + end - allocated
                            allocated = end
                        }
                    }

                    val placeables = Array(totalRows * columns) { idx ->
                        val c = idx % columns
                        measurables[idx].measure(
                            Constraints(
                                minWidth = colWidths[c],
                                maxWidth = colWidths[c],
                                minHeight = minRowPx,
                                maxHeight = Constraints.Infinity,
                            ),
                        )
                    }
                    val rowHeights = IntArray(totalRows) { rIdx ->
                        var h = minRowPx
                        for (c in 0 until columns) {
                            h = max(h, placeables[rIdx * columns + c].height)
                        }
                        h
                    }
                    metrics.colWidths = colWidths
                    metrics.rowHeights = rowHeights

                    val totalWidth = colWidths.sum()
                    val totalHeight = rowHeights.sum()
                    layout(totalWidth, totalHeight) {
                        var y = 0
                        for (rIdx in 0 until totalRows) {
                            val rh = rowHeights[rIdx]
                            var x = 0
                            for (c in 0 until columns) {
                                val p = placeables[rIdx * columns + c]
                                p.placeRelative(x, y + (rh - p.height) / 2)
                                x += colWidths[c]
                            }
                            y += rh
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TableMiniAction(
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun TableCellSlot(
    raw: String,
    externalRevision: Int,
    style: TextStyle,
    alignment: Alignment,
    palette: WorkspaceMarkdownPalette,
    readOnly: Boolean,
    focused: Boolean,
    onRequestFocus: () -> Unit,
    onFocusAcquired: () -> Unit,
    onLostFocus: () -> Unit,
    onEdit: (String) -> Unit,
    onEnter: () -> Unit,
    onFlush: () -> Unit,
    onQuote: ((String) -> Unit)?,
    onLink: (String) -> Unit,
) {
    if (focused) {
        val initial = remember { WorkspaceMarkdownTables.unescapeCell(raw) }
        val cellState = remember { TextFieldState(initial, TextRange(initial.length)) }
        val focusRequester = remember { FocusRequester() }
        var hadFocus by remember { mutableStateOf(false) }
        val latestFlush by rememberUpdatedState(onFlush)
        val latestPalette by rememberUpdatedState(palette)
        DisposableEffect(Unit) {
            onDispose { latestFlush() }
        }
        LaunchedEffect(Unit) {
            focusRequester.requestFocus()
            delay(350)
            onFocusAcquired()
        }
        // Not keyed on raw: raw also changes when this cell's own edit comes back, by which time the
        // field may hold newer input (fast typing, an IME composing) that the echo would overwrite.
        val latestRaw by rememberUpdatedState(raw)
        LaunchedEffect(externalRevision) {
            if (WorkspaceMarkdownTables.escapeCell(cellState.text.toString()).trim() != latestRaw.trim()) {
                cellState.setTextAndPlaceCursorAtEnd(WorkspaceMarkdownTables.unescapeCell(latestRaw))
            }
        }
        LaunchedEffect(cellState) {
            snapshotFlow { cellState.text }
                .distinctUntilChanged { a, b -> a === b || (a.length == b.length && a.contentEquals(b)) }
                .collect { onEdit(it.toString()) }
        }
        val noNewlineTransform = remember {
            InputTransformation {
                val text = asCharSequence()
                if ('\n' in text || '\r' in text) {
                    val cleaned = text.toString().replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ')
                    replace(0, length, cleaned)
                }
            }
        }
        val cellOutputTransform = remember {
            var lastText: String? = null
            var lastSpans: List<WorkspaceMarkdownSpan> = emptyList()
            var lastQuotes: List<WorkspaceMarkdownSpan> = emptyList()
            OutputTransformation {
                val seq = asCharSequence()
                if (seq.length <= 2_000) {
                    val spans = if (lastText != null && seq.length == lastText!!.length && seq.contentEquals(lastText!!)) {
                        lastSpans
                    } else {
                        val current = seq.toString()
                        WorkspaceMarkdownAnalyzer.analyze(current).spans.also {
                            lastText = current
                            lastSpans = it
                            lastQuotes = workspaceQuotedSpans(current, it)
                        }
                    }
                    val currentPalette = latestPalette
                    for (span in spans) {
                        if (span.style != WorkspaceMarkdownStyle.HEADING && span.start < span.end && span.end <= length) {
                            addStyle(workspaceMarkdownSpanStyle(span, currentPalette, false, TextUnit.Unspecified), span.start, span.end)
                        }
                    }
                    if (currentPalette.quoted.isSpecified) {
                        for (span in lastQuotes) addStyle(SpanStyle(color = currentPalette.quoted), span.start, span.end)
                    }
                }
                latestPalette.selection?.let { style ->
                    val range = selection
                    if (!range.collapsed) addStyle(style, range.min, range.max)
                }
            }
        }
        Box(
            modifier = Modifier
                .defaultMinSize(minHeight = 34.dp)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            contentAlignment = alignment,
        ) {
            CompositionLocalProvider(LocalTextSelectionColors provides readingFieldSelectionColors()) {
                BasicTextField(
                    state = cellState,
                    textStyle = style.copy(color = MaterialTheme.colorScheme.onSurface),
                    lineLimits = TextFieldLineLimits.MultiLine(),
                    inputTransformation = noNewlineTransform,
                    outputTransformation = cellOutputTransform,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    onKeyboardAction = {
                        latestFlush()
                        onEnter()
                    },
                    cursorBrush = SolidColor(LocalReadingColors.current?.caret ?: MaterialTheme.colorScheme.primary),
                    modifier = Modifier
                        .fillMaxWidth()
                        .workspaceQuote(cellState, onQuote)
                        .focusRequester(focusRequester)
                        .onFocusChanged { focusState ->
                            if (focusState.isFocused) {
                                hadFocus = true
                                onFocusAcquired()
                            } else if (hadFocus) {
                                latestFlush()
                                onLostFocus()
                            }
                        }
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown && (event.key == Key.Enter || event.key == Key.NumPadEnter)) {
                                latestFlush()
                                onEnter()
                                true
                            } else false
                        },
                )
            }
        }
    } else {
        val rendered = remember(raw, palette) {
            buildCellAnnotatedString(WorkspaceMarkdownTables.renderCell(raw), palette)
        }
        val hasLinks = remember(rendered) {
            rendered.getStringAnnotations(TABLE_LINK_TAG, 0, rendered.length).isNotEmpty()
        }
        Box(
            modifier = Modifier
                .defaultMinSize(minHeight = 34.dp)
                .then(if (!readOnly) Modifier.clickable(onClick = onRequestFocus) else Modifier)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            contentAlignment = alignment,
        ) {
            if (readOnly && hasLinks) {
                ClickableText(
                    text = rendered,
                    style = style,
                    onClick = { offset ->
                        rendered.getStringAnnotations(TABLE_LINK_TAG, offset, offset).firstOrNull()?.let { onLink(it.item) }
                    },
                )
            } else {
                Text(text = rendered, style = style)
            }
        }
    }
}
