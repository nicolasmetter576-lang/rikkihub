package me.rerere.rikkihub.data.board

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.rikkihub.utils.JsonInstant
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sqrt

/** Editor save payload compiled atomically on the host against the true unfiltered branch snapshot. */
data class MapEditSaveRequest(
    val requestId: String,
    val boardId: String,
    val baseRevisionId: String?,
    val panelId: String,
    val nodePath: String,
    val layerId: String,
    val terrainChanged: Boolean = false,
    val fogChanged: Boolean = false,
    val terrainLockedChanged: Boolean = false,
    val unitsChanged: Boolean = false,
    val forceOverwrite: Boolean = false,
    val terrainLocked: Boolean? = null,
    val layer: JsonObject? = null,
    val unitPatches: List<JsonObject> = emptyList(),
    val unitCreates: List<JsonObject> = emptyList(),
    val unitRemoves: List<String> = emptyList(),
    val currentChanged: Boolean = false,
    val current: String? = null,
    val conversionGrid: JsonObject? = null,
)

internal sealed interface MapEditSaveOutcome {
    data class Applied(
        val ops: List<BoardOp>,
        val createdUnitIds: Map<String, String> = emptyMap(),
    ) : MapEditSaveOutcome

    data class Conflict(val reason: String) : MapEditSaveOutcome
    data class Rejected(val reason: String) : MapEditSaveOutcome
    data object ConfirmGridSnap : MapEditSaveOutcome
}

/**
 * Pure geometry, rasterization, fog of war, free canvas, tree walk and editor-save compiler for v2 maps
 * (`{"type":"map","version":2}`), shared by the map tools, node validation, viewer projection, spatial digest and
 * guards. `board-map.js` implements the same geometry formulas; both sides are checked against
 * `test/resources/board/map-geometry-golden.json`. Parity always uses `n and 1`, never `n % 2`, because out-of-bounds
 * neighbours have negative coordinates.
 */
internal object BoardMap {
    const val MIN_SIDE = 2
    const val MAX_SIDE = 80
    const val MAX_GRID_CELLS = 3600
    const val MAX_LAYERS = 8
    // Sized so one map stays well inside BoardLimits.PANEL_BYTES and its units inside STATE_BYTES.
    const val MAX_RULES = 120
    const val MAX_CELL_ENTRIES = 800
    const val MAX_EDGE_ENTRIES = 800
    const val MAX_ZONES = 48
    const val MAX_UNITS_PER_LAYER = 60
    const val MAX_UNITS_BYTES = 24 * 1024
    const val MAX_VECTORS = 160
    const val MAX_VECTOR_POINTS = 64
    const val MAX_TOTAL_VECTOR_POINTS = 1200
    const val MAX_FOG_SHAPES = 120
    const val MIN_WORLD = 120.0
    const val MAX_WORLD = 2400.0

    val EDGE_PRESETS: Map<String, Passable> = mapOf(
        "wall_thick" to Passable.BLOCKED,
        "wall" to Passable.BLOCKED,
        "wall_half" to Passable.SOFT,
        "dashed" to Passable.OPEN,
        "dotted" to Passable.OPEN,
        "glass" to Passable.BLOCKED,
        "door_open" to Passable.OPEN,
        "door_closed" to Passable.DOOR_CLOSED,
        "door_locked" to Passable.DOOR_LOCKED,
        "fence" to Passable.BLOCKED,
        "river_bank" to Passable.BLOCKED,
        "hidden" to Passable.OPEN,
    )
    val PATTERNS = setOf("solid", "hatch", "crosshatch", "dots", "water", "wood", "tile", "foliage", "stairs", "shadow")
    val FILL_TOKENS = setOf("surface-low", "surface-2", "accent-soft", "info-soft", "ok-soft", "warn-soft", "danger-soft", "muted-soft")
    val RULE_OPS = setOf("rect_fill", "cells_fill", "cells_clear", "rect_border", "region_border", "edge_line", "edge_clear_rect")
    val VECTOR_KINDS = setOf("polygon", "polyline", "bezier", "ellipse", "rect")
    private val EDGE_STYLE_KEYS = listOf("preset", "width", "dash", "color", "opacity", "double", "passable")
    private val CELL_STYLE_KEYS = listOf("fill", "pattern", "patternRotate")
    private val UNIT_BIND_FIELDS = listOf(
        "markersBind" to "markers",
        "pathsBind" to "paths",
        "layerBind" to "layer",
        "currentBind" to "current",
    )
    private val MUSTACHE_REF = Regex("\\{\\{\\s*([\\w.$:-]+)\\s*\\}\\}")

    enum class Passable(val wire: String) {
        OPEN("open"), SOFT("soft"), DOOR_CLOSED("door_closed"), DOOR_LOCKED("door_locked"), BLOCKED("blocked");

        companion object {
            fun of(wire: String?): Passable? = entries.firstOrNull { it.wire == wire }
        }
    }

    data class Cell(val c: Int, val r: Int) {
        val key: String get() = "$c,$r"
    }

    data class Grid(
        val hex: Boolean,
        val cols: Int,
        val rows: Int,
        val cellSize: Double,
        val cellHeight: Double,
        val gap: Double,
        val pointy: Boolean,
        /** odd-r / odd-q when true, even-r / even-q when false. */
        val odd: Boolean,
        val coordLabels: Boolean,
        val free: Boolean = false,
        val worldWidth: Double = (cols * cellSize).coerceIn(MIN_WORLD, MAX_WORLD),
        val worldHeight: Double = (rows * cellHeight).coerceIn(MIN_WORLD, MAX_WORLD),
        val snap: Boolean = false,
        val snapSubdiv: Int = 1,
    ) {
        val cellCount: Int get() = cols * rows

        fun inBounds(c: Int, r: Int): Boolean = c in 0 until cols && r in 0 until rows
        fun inBounds(cell: Cell): Boolean = inBounds(cell.c, cell.r)
        fun clamp(cell: Cell): Cell = Cell(cell.c.coerceIn(0, cols - 1), cell.r.coerceIn(0, rows - 1))
        fun inWorld(x: Double, y: Double): Boolean = x in 0.0..worldWidth && y in 0.0..worldHeight
        fun clampWorld(x: Double, y: Double): Pair<Double, Double> =
            x.coerceIn(0.0, worldWidth) to y.coerceIn(0.0, worldHeight)

        val pad: DoubleArray
            get() = when {
                free -> if (coordLabels) doubleArrayOf(20.0, 18.0, 10.0, 10.0) else doubleArrayOf(0.0, 0.0, 0.0, 0.0)
                coordLabels -> doubleArrayOf(20.0, 18.0, 10.0, 10.0)
                else -> {
                    val p = max(8.0, ceil(gap / 2) + 4)
                    doubleArrayOf(p, p, p, p)
                }
            }
    }

    data class Zone(val id: String, val label: String, val cells: Set<Cell>)

    data class FreeZone(val id: String, val label: String, val raw: JsonObject)

    data class LocatedMap(
        val nodePath: String,
        val node: JsonObject,
        val inDock: Boolean = false,
    )

    data class Raster(
        val cells: Map<Cell, JsonObject>,
        val edges: Map<String, JsonObject>,
        val diagnostics: List<String>,
    )

    data class Route(val cells: List<Cell>, val cost: Int, val closedDoors: Int)

    sealed interface RouteResult {
        data class Found(val route: Route) : RouteResult
        data class Blocked(val byLockedDoor: Boolean) : RouteResult
    }

    // ---------- parsing ----------

    fun isV2(node: JsonObject): Boolean =
        node.str("type") == "map" && (node.num("version") ?: 1.0) >= 2.0

    fun layers(node: JsonObject): List<JsonObject> =
        (node["layers"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

    fun isTerrainLocked(node: JsonObject): Boolean =
        (node["terrainLocked"] as? JsonPrimitive)?.booleanOrNull == true

    fun isFogEnabled(layer: JsonObject): Boolean =
        ((layer["fog"] as? JsonObject)?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true

    fun parseGrid(layer: JsonObject): Grid {
        val g = layer["grid"] as? JsonObject ?: JsonObject(emptyMap())
        var cols = (layer.num("cols") ?: 12.0).toInt().coerceIn(MIN_SIDE, MAX_SIDE)
        var rows = (layer.num("rows") ?: 8.0).toInt().coerceIn(MIN_SIDE, MAX_SIDE)
        if (cols * rows > MAX_GRID_CELLS) rows = (MAX_GRID_CELLS / cols).coerceAtLeast(MIN_SIDE)
        if (cols * rows > MAX_GRID_CELLS) cols = (MAX_GRID_CELLS / rows).coerceAtLeast(MIN_SIDE)
        val type = g.str("type")
        val free = type == "free"
        val hex = type == "hex"
        val size = (g.num("cellSize") ?: 32.0).coerceIn(8.0, 96.0)
        val height = if (hex || free) size else (g.num("cellHeight") ?: size).coerceIn(8.0, 96.0)
        val pointy = g.str("hexOrientation") != "flat"
        val offset = g.str("hexOffset")
        val odd = if (pointy) offset != "even-r" else offset != "even-q"
        val wb = layer["worldBounds"] as? JsonObject
        val defaultW = (cols * size).coerceIn(MIN_WORLD, MAX_WORLD)
        val defaultH = (rows * height).coerceIn(MIN_WORLD, MAX_WORLD)
        val worldWidth = (wb?.num("width") ?: defaultW).coerceIn(MIN_WORLD, MAX_WORLD)
        val worldHeight = (wb?.num("height") ?: defaultH).coerceIn(MIN_WORLD, MAX_WORLD)
        return Grid(
            hex = hex,
            cols = cols,
            rows = rows,
            cellSize = size,
            cellHeight = height,
            gap = if (free) 0.0 else (g.num("cellGap") ?: 0.0).coerceIn(0.0, 16.0),
            pointy = pointy,
            odd = odd,
            coordLabels = (g["coordLabels"] as? JsonPrimitive)?.booleanOrNull ?: !free,
            free = free,
            worldWidth = worldWidth,
            worldHeight = worldHeight,
            snap = (g["snap"] as? JsonPrimitive)?.booleanOrNull ?: false,
            snapSubdiv = (g.num("snapSubdiv")?.toInt() ?: 1).coerceIn(1, 4),
        )
    }

    // ---------- tree traversal (matches board.js renderNode path strings) ----------

    fun walkV2Maps(tree: JsonElement, prefix: String = "r", inDock: Boolean = false): List<LocatedMap> {
        val out = mutableListOf<LocatedMap>()
        fun visit(el: JsonElement, path: String) {
            when (el) {
                is JsonArray -> el.forEachIndexed { idx, item -> visit(item, "$path.$idx") }
                is JsonObject -> {
                    if (isV2(el)) {
                        out += LocatedMap(path, el, inDock)
                        return
                    }
                    (el["children"] as? JsonArray)?.let { children ->
                        val childPrefix = if (el.str("type") == "collapse") "$path.c" else path
                        children.forEachIndexed { idx, child -> visit(child, "$childPrefix.$idx") }
                    }
                    (el["tabs"] as? JsonArray)?.forEachIndexed { ti, tab ->
                        val tabPath = "$path.t$ti"
                        when (tab) {
                            is JsonObject -> {
                                if (isV2(tab)) {
                                    out += LocatedMap(tabPath, tab, inDock)
                                } else {
                                    (tab["children"] as? JsonArray)?.forEachIndexed { ci, child ->
                                        visit(child, "$tabPath.$ci")
                                    }
                                    tab["content"]?.let { content -> visit(content, "$tabPath.content") }
                                }
                            }
                            is JsonArray -> tab.forEachIndexed { ci, child -> visit(child, "$tabPath.$ci") }
                            else -> Unit
                        }
                    }
                    (el["itemTab"] as? JsonObject)?.let { itemTab ->
                        (itemTab["children"] as? JsonArray)?.forEachIndexed { ci, child ->
                            visit(child, "$path.itemTab.$ci")
                        }
                        itemTab["content"]?.let { content -> visit(content, "$path.itemTab.content") }
                    }
                    el["item"]?.let { item -> visit(item, "$path.item") }
                }
                else -> Unit
            }
        }
        visit(tree, prefix)
        return out
    }

    fun walkPanelV2Maps(panel: BoardPanel, readBlob: (String) -> String?): List<LocatedMap> {
        if (panel.type != BoardPanelType.COMPONENT) return emptyList()
        val out = mutableListOf<LocatedMap>()
        readBlob(panel.contentHash)?.let { parseJsonTree(it) }?.let { tree ->
            out += walkV2Maps(tree, prefix = "r", inDock = false)
        }
        panel.dockHash?.let(readBlob)?.let { parseJsonTree(it) }?.let { dockTree ->
            out += walkV2Maps(dockTree, prefix = "d", inDock = true)
        }
        return out
    }

    /**
     * Replaces the v2 map at [nodePath] with [next], preserving every sibling node and unknown field.
     * When [nodePath] is null (legacy panel-only tools), replaces the first v2 map in [walkV2Maps] order.
     */
    fun replaceV2MapAt(
        tree: JsonElement,
        nodePath: String?,
        next: JsonObject,
        prefix: String = "r",
    ): JsonElement? {
        val targetPath = nodePath ?: walkV2Maps(tree, prefix).firstOrNull()?.nodePath ?: return null

        fun replace(el: JsonElement, path: String): JsonElement? = when (el) {
            is JsonArray -> {
                var replaced: MutableList<JsonElement>? = null
                for (i in el.indices) {
                    val updated = replace(el[i], "$path.$i")
                    if (updated != null) {
                        replaced = el.toMutableList()
                        replaced[i] = updated
                        break
                    }
                }
                replaced?.let(::JsonArray)
            }
            is JsonObject -> {
                if (isV2(el)) {
                    if (path == targetPath) next else null
                } else {
                    var result: JsonObject? = null
                    (el["children"] as? JsonArray)?.let { children ->
                        val childPrefix = if (el.str("type") == "collapse") "$path.c" else path
                        for (i in children.indices) {
                            val updated = replace(children[i], "$childPrefix.$i")
                            if (updated != null) {
                                val nextChildren = children.toMutableList().also { it[i] = updated }
                                result = JsonObject(el + ("children" to JsonArray(nextChildren)))
                                break
                            }
                        }
                    }
                    if (result == null) {
                        (el["tabs"] as? JsonArray)?.let { tabs ->
                            for (ti in tabs.indices) {
                                val tab = tabs[ti]
                                val tabPath = "$path.t$ti"
                                val updatedTab: JsonElement? = when (tab) {
                                    is JsonObject -> {
                                        if (isV2(tab)) {
                                            if (tabPath == targetPath) next else null
                                        } else {
                                            var tabRes: JsonObject? = null
                                            (tab["children"] as? JsonArray)?.let { tc ->
                                                for (ci in tc.indices) {
                                                    val u = replace(tc[ci], "$tabPath.$ci")
                                                    if (u != null) {
                                                        val nextTc = tc.toMutableList().also { it[ci] = u }
                                                        tabRes = JsonObject(tab + ("children" to JsonArray(nextTc)))
                                                        break
                                                    }
                                                }
                                            }
                                            if (tabRes == null && tab["content"] != null) {
                                                replace(tab["content"]!!, "$tabPath.content")?.let { u ->
                                                    tabRes = JsonObject(tab + ("content" to u))
                                                }
                                            }
                                            tabRes
                                        }
                                    }
                                    is JsonArray -> {
                                        var arrRes: JsonArray? = null
                                        for (ci in tab.indices) {
                                            val u = replace(tab[ci], "$tabPath.$ci")
                                            if (u != null) {
                                                arrRes = JsonArray(tab.toMutableList().also { it[ci] = u })
                                                break
                                            }
                                        }
                                        arrRes
                                    }
                                    else -> null
                                }
                                if (updatedTab != null) {
                                    val nextTabs = tabs.toMutableList().also { it[ti] = updatedTab }
                                    result = JsonObject(el + ("tabs" to JsonArray(nextTabs)))
                                    break
                                }
                            }
                        }
                    }
                    if (result == null) {
                        (el["itemTab"] as? JsonObject)?.let { itemTab ->
                            var updatedItemTab: JsonObject? = null
                            (itemTab["children"] as? JsonArray)?.let { ic ->
                                for (ci in ic.indices) {
                                    val u = replace(ic[ci], "$path.itemTab.$ci")
                                    if (u != null) {
                                        updatedItemTab = JsonObject(itemTab + ("children" to JsonArray(ic.toMutableList().also { it[ci] = u })))
                                        break
                                    }
                                }
                            }
                            if (updatedItemTab == null && itemTab["content"] != null) {
                                replace(itemTab["content"]!!, "$path.itemTab.content")?.let { u ->
                                    updatedItemTab = JsonObject(itemTab + ("content" to u))
                                }
                            }
                            if (updatedItemTab != null) {
                                result = JsonObject(el + ("itemTab" to updatedItemTab))
                            }
                        }
                    }
                    if (result == null && el["item"] != null) {
                        replace(el["item"]!!, "$path.item")?.let { u ->
                            result = JsonObject(el + ("item" to u))
                        }
                    }
                    result
                }
            }
            else -> null
        }
        return replace(tree, prefix)
    }

    private fun parseJsonTree(raw: String): JsonElement? {
        val t = raw.trim()
        if (!t.startsWith("{") && !t.startsWith("[")) return null
        return runCatching { JsonInstant.parseToJsonElement(t) }.getOrNull()
    }

    // ---------- hex coordinates ----------

    private fun halfFloor(n: Int) = (n - (n and 1)) / 2
    private fun halfCeil(n: Int) = (n + (n and 1)) / 2

    /** Offset `(col, row)` → axial `(q, r)`. */
    fun toAxial(grid: Grid, c: Int, r: Int): Pair<Int, Int> = when {
        grid.pointy && grid.odd -> (c - halfFloor(r)) to r
        grid.pointy -> (c - halfCeil(r)) to r
        grid.odd -> c to (r - halfFloor(c))
        else -> c to (r - halfCeil(c))
    }

    /** Axial `(q, r)` → offset cell. */
    fun fromAxial(grid: Grid, q: Int, r: Int): Cell = when {
        grid.pointy && grid.odd -> Cell(q + halfFloor(r), r)
        grid.pointy -> Cell(q + halfCeil(r), r)
        grid.odd -> Cell(q, r + halfFloor(q))
        else -> Cell(q, r + halfCeil(q))
    }

    /** Matches JS `Math.round(x)` (`floor(x + 0.5)`) so ties round identically across Kotlin and JS. */
    private fun jsRound(x: Double): Int = floor(x + 0.5).toInt()

    fun cubeRound(qf: Double, rf: Double): Pair<Int, Int> {
        val sf = -qf - rf
        var qi = jsRound(qf)
        var ri = jsRound(rf)
        val si = jsRound(sf)
        val dq = abs(qi - qf)
        val dr = abs(ri - rf)
        val ds = abs(si - sf)
        if (dq > dr && dq > ds) qi = -ri - si
        else if (dr > ds) ri = -qi - si
        return qi to ri
    }

    /** Shared axial directions for pointy and flat; edge `d` joins vertices `d` and `d+1`. */
    private val AXIAL_DIRS = arrayOf(1 to 0, 0 to 1, -1 to 1, -1 to 0, 0 to -1, 1 to -1)
    val HEX_SIDES_POINTY = listOf("E", "SE", "SW", "W", "NW", "NE")
    val HEX_SIDES_FLAT = listOf("SE", "S", "SW", "NW", "N", "NE")
    val SQUARE_SIDES = listOf("N", "E", "S", "W")
    private val SQUARE_DIRS = arrayOf(0 to -1, 1 to 0, 0 to 1, -1 to 0)

    fun sides(grid: Grid): List<String> = when {
        !grid.hex -> SQUARE_SIDES
        grid.pointy -> HEX_SIDES_POINTY
        else -> HEX_SIDES_FLAT
    }

    /** Neighbours in side order (may be out of bounds). */
    fun neighbors(grid: Grid, cell: Cell): List<Cell> {
        if (!grid.hex) return SQUARE_DIRS.map { (dc, dr) -> Cell(cell.c + dc, cell.r + dr) }
        val (q, r) = toAxial(grid, cell.c, cell.r)
        return AXIAL_DIRS.map { (dq, dr) -> fromAxial(grid, q + dq, r + dr) }
    }

    fun distance(grid: Grid, a: Cell, b: Cell): Int {
        if (!grid.hex) return max(abs(a.c - b.c), abs(a.r - b.r))
        val (q1, r1) = toAxial(grid, a.c, a.r)
        val (q2, r2) = toAxial(grid, b.c, b.r)
        return (abs(q1 - q2) + abs(r1 - r2) + abs((-q1 - r1) - (-q2 - r2))) / 2
    }

    // ---------- pixel geometry (matches board-map.js) ----------

    fun canvasSize(grid: Grid): Pair<Double, Double> {
        val (pl, pt, pr, pb) = grid.pad
        if (grid.free) {
            return (pl + pr + grid.worldWidth) to (pt + pb + grid.worldHeight)
        }
        if (!grid.hex) {
            return (pl + pr + grid.cols * grid.cellSize + max(0, grid.cols - 1) * grid.gap) to
                (pt + pb + grid.rows * grid.cellHeight + max(0, grid.rows - 1) * grid.gap)
        }
        val p = grid.cellSize + grid.gap
        val rg = p / sqrt(3.0)
        return if (grid.pointy) {
            val extra = if (grid.odd) (if (grid.rows > 1) 0.5 else 0.0) else 0.5
            (pl + pr + p * (grid.cols + extra)) to (pt + pb + rg * (1.5 * grid.rows + 0.5))
        } else {
            val extraQ = if (grid.odd) (if (grid.cols > 1) 0.5 else 0.0) else 0.5
            (pl + pr + rg * (1.5 * grid.cols + 0.5)) to (pt + pb + p * (grid.rows + extraQ))
        }
    }

    fun center(grid: Grid, c: Double, r: Double): Pair<Double, Double> {
        val (padL, padT) = grid.pad.let { it[0] to it[1] }
        if (!grid.hex) {
            return (padL + c * (grid.cellSize + grid.gap) + grid.cellSize / 2) to
                (padT + r * (grid.cellHeight + grid.gap) + grid.cellHeight / 2)
        }
        // Fractional offsets (marker offsets) are applied on top of the integer cell's centre.
        val ci = floor(c).toInt()
        val ri = floor(r).toInt()
        val base = hexCenterInt(grid, ci, ri)
        val step = grid.cellSize + grid.gap
        return (base.first + (c - ci) * step) to (base.second + (r - ri) * step)
    }

    private fun hexCenterInt(grid: Grid, c: Int, r: Int): Pair<Double, Double> {
        val (padL, padT) = grid.pad.let { it[0] to it[1] }
        val p = grid.cellSize + grid.gap
        val rg = p / sqrt(3.0)
        val (q, ar) = toAxial(grid, c, r)
        return if (grid.pointy) {
            val ox = padL + (if (grid.odd) 0.5 else 1.0) * p
            val oy = padT + rg
            (ox + p * (q + 0.5 * ar)) to (oy + 1.5 * rg * ar)
        } else {
            val ox = padL + rg
            val oy = padT + (if (grid.odd) 0.5 else 1.0) * p
            (ox + 1.5 * rg * q) to (oy + p * (ar + 0.5 * q))
        }
    }

    fun cellCenter(grid: Grid, cell: Cell): Pair<Double, Double> =
        if (grid.hex) hexCenterInt(grid, cell.c, cell.r) else center(grid, cell.c.toDouble(), cell.r.toDouble())

    /** Inverse grid mapping: canvas coordinates `(wx, wy)` → grid `Cell` (may be out of bounds). */
    fun pointToCell(grid: Grid, wx: Double, wy: Double): Cell {
        if (grid.free) {
            return Cell(floor(wx / grid.cellSize).toInt(), floor(wy / grid.cellHeight).toInt())
        }
        val (padL, padT) = grid.pad[0] to grid.pad[1]
        if (!grid.hex) {
            val dx = grid.cellSize + grid.gap
            val dy = grid.cellHeight + grid.gap
            val c = floor((wx - padL + grid.gap / 2.0) / dx).toInt()
            val r = floor((wy - padT + grid.gap / 2.0) / dy).toInt()
            return Cell(c, r)
        }
        val p = grid.cellSize + grid.gap
        val rg = p / sqrt(3.0)
        val (qi, ri) = if (grid.pointy) {
            val ox = padL + (if (grid.odd) 0.5 else 1.0) * p
            val oy = padT + rg
            val rf = (wy - oy) / (1.5 * rg)
            val qf = (wx - ox) / p - 0.5 * rf
            cubeRound(qf, rf)
        } else {
            val ox = padL + rg
            val oy = padT + (if (grid.odd) 0.5 else 1.0) * p
            val qf = (wx - ox) / (1.5 * rg)
            val rf = (wy - oy) / p - 0.5 * qf
            cubeRound(qf, rf)
        }
        return fromAxial(grid, qi, ri)
    }

    // ---------- free canvas canonical geometry ----------

    fun parsePoint(el: JsonElement): Pair<Double, Double>? {
        val arr = el as? JsonArray ?: return null
        if (arr.size != 2) return null
        val x = (arr[0] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }
            ?.takeIf { it.isFinite() } ?: return null
        val y = (arr[1] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }
            ?.takeIf { it.isFinite() } ?: return null
        return x to y
    }

    fun parsePoints(el: JsonElement?, maxPoints: Int = MAX_VECTOR_POINTS): List<Pair<Double, Double>> {
        val arr = el as? JsonArray ?: return emptyList()
        return arr.take(maxPoints).mapNotNull(::parsePoint)
    }

    fun pointToSegmentDist(px: Double, py: Double, ax: Double, ay: Double, bx: Double, by: Double): Double {
        val dx = bx - ax
        val dy = by - ay
        val lenSq = dx * dx + dy * dy
        if (lenSq <= 1e-12) return hypot(px - ax, py - ay)
        val t = (((px - ax) * dx + (py - ay) * dy) / lenSq).coerceIn(0.0, 1.0)
        return hypot(px - (ax + t * dx), py - (ay + t * dy))
    }

    private fun cross(ox: Double, oy: Double, ax: Double, ay: Double, bx: Double, by: Double): Double =
        (ax - ox) * (by - oy) - (ay - oy) * (bx - ox)

    fun segmentsIntersect(
        ax: Double, ay: Double, bx: Double, by: Double,
        cx: Double, cy: Double, dx: Double, dy: Double,
    ): Boolean {
        val eps = 1e-9
        if (max(ax, bx) < min(cx, dx) - eps || max(cx, dx) < min(ax, bx) - eps ||
            max(ay, by) < min(cy, dy) - eps || max(cy, dy) < min(ay, by) - eps
        ) return false
        val d1 = cross(cx, cy, dx, dy, ax, ay)
        val d2 = cross(cx, cy, dx, dy, bx, by)
        val d3 = cross(ax, ay, bx, by, cx, cy)
        val d4 = cross(ax, ay, bx, by, dx, dy)
        if (((d1 > eps && d2 < -eps) || (d1 < -eps && d2 > eps)) &&
            ((d3 > eps && d4 < -eps) || (d3 < -eps && d4 > eps))
        ) return true
        return pointToSegmentDist(ax, ay, cx, cy, dx, dy) <= 1e-6 ||
            pointToSegmentDist(bx, by, cx, cy, dx, dy) <= 1e-6 ||
            pointToSegmentDist(cx, cy, ax, ay, bx, by) <= 1e-6 ||
            pointToSegmentDist(dx, dy, ax, ay, bx, by) <= 1e-6
    }

    fun segmentToSegmentDist(
        ax: Double, ay: Double, bx: Double, by: Double,
        cx: Double, cy: Double, dx: Double, dy: Double,
    ): Double {
        if (segmentsIntersect(ax, ay, bx, by, cx, cy, dx, dy)) return 0.0
        return minOf(
            pointToSegmentDist(ax, ay, cx, cy, dx, dy),
            pointToSegmentDist(bx, by, cx, cy, dx, dy),
            pointToSegmentDist(cx, cy, ax, ay, bx, by),
            pointToSegmentDist(dx, dy, ax, ay, bx, by),
        )
    }

    /** Ray-casting point-in-polygon with boundary inclusion. */
    fun pointInPolygon(pts: List<Pair<Double, Double>>, x: Double, y: Double): Boolean {
        if (pts.size < 3) return false
        for (i in pts.indices) {
            val a = pts[i]
            val b = pts[(i + 1) % pts.size]
            if (pointToSegmentDist(x, y, a.first, a.second, b.first, b.second) <= 1e-6) return true
        }
        var inside = false
        var j = pts.size - 1
        for (i in pts.indices) {
            val (xi, yi) = pts[i]
            val (xj, yj) = pts[j]
            if ((yi > y) != (yj > y)) {
                val xIntersect = xi + (y - yi) * (xj - xi) / (yj - yi)
                if (x < xIntersect) inside = !inside
            }
            j = i
        }
        return inside
    }

    /**
     * Flattens a Catmull-Rom spline through [pts] using the exact SVG cubic Bezier control-point formula
     * (`C1 = Pi + (Pi+1 - Pi-1)/6`, `C2 = Pi+1 - (Pi+2 - Pi)/6`), sampled at [stepsPerSpan] (default 16) segments/span.
     */
    fun catmullRomFlatten(
        pts: List<Pair<Double, Double>>,
        closed: Boolean = false,
        stepsPerSpan: Int = 16,
    ): List<Pair<Double, Double>> {
        if (pts.size < 2) return pts
        val n = pts.size
        val steps = stepsPerSpan.coerceAtLeast(1)
        val spans = if (closed) n else n - 1
        fun ptAt(idx: Int): Pair<Double, Double> =
            if (closed) pts[((idx % n) + n) % n] else pts[idx.coerceIn(0, n - 1)]

        val out = ArrayList<Pair<Double, Double>>(spans * steps + 1)
        out += pts[0]
        for (i in 0 until spans) {
            val p0 = ptAt(i - 1)
            val p1 = ptAt(i)
            val p2 = ptAt(i + 1)
            val p3 = ptAt(i + 2)
            val c1x = p1.first + (p2.first - p0.first) / 6.0
            val c1y = p1.second + (p2.second - p0.second) / 6.0
            val c2x = p2.first - (p3.first - p1.first) / 6.0
            val c2y = p2.second - (p3.second - p1.second) / 6.0
            for (s in 1..steps) {
                val t = s.toDouble() / steps
                val mt = 1.0 - t
                val x = mt * mt * mt * p1.first +
                    3.0 * mt * mt * t * c1x +
                    3.0 * mt * t * t * c2x +
                    t * t * t * p2.first
                val y = mt * mt * mt * p1.second +
                    3.0 * mt * mt * t * c1y +
                    3.0 * mt * t * t * c2y +
                    t * t * t * p2.second
                out += x to y
            }
        }
        return out
    }

    /** Canonical stroke width for vectors (`strokeWidth`, with legacy `width` read alias on `bezier`/`polyline`). */
    fun vectorStrokeWidth(vec: JsonObject): Double {
        val kind = vec.str("kind")
        val explicit = vec.num("strokeWidth")
            ?: if (kind == "bezier" || kind == "polyline") vec.num("width") else null
        if (explicit != null) return explicit.coerceIn(0.5, 64.0)
        return when (vec.str("borderPreset")) {
            "wall_thick" -> 4.5
            "wall", "door_open", "door_closed", "door_locked" -> 3.0
            "wall_half" -> 2.5
            "river_bank" -> 3.2
            "glass" -> 2.6
            "dashed", "fence" -> 1.8
            "dotted" -> 1.5
            "hidden" -> 0.0
            else -> 2.0
        }
    }

    fun vectorPassable(vec: JsonObject): Passable {
        Passable.of(vec.str("passable"))?.let { return it }
        vec.str("borderPreset")?.let { EDGE_PRESETS[it]?.let { p -> return p } }
        return Passable.OPEN
    }

    private fun parseRectBounds(obj: JsonObject): DoubleArray? {
        val nested = obj["rect"] as? JsonObject
        val src = nested ?: obj
        val x = src.num("x")
        val y = src.num("y")
        val w = src.num("width")
        val h = src.num("height")
        if (x != null && y != null && w != null && h != null && w > 0.0 && h > 0.0) {
            return doubleArrayOf(x, y, x + w, y + h)
        }
        val from = src["from"]?.let(::parsePoint)
        val to = src["to"]?.let(::parsePoint)
        if (from != null && to != null) {
            val x0 = min(from.first, to.first)
            val y0 = min(from.second, to.second)
            val x1 = max(from.first, to.first)
            val y1 = max(from.second, to.second)
            if (x1 > x0 && y1 > y0) return doubleArrayOf(x0, y0, x1, y1)
        }
        return null
    }

    private fun parseCircle(obj: JsonObject): DoubleArray? {
        val src = (obj["circle"] as? JsonObject) ?: obj
        val center = src["center"]?.let(::parsePoint) ?: return null
        val radius = src.num("radius")?.takeIf { it > 0.0 } ?: return null
        return doubleArrayOf(center.first, center.second, radius)
    }

    fun segmentIntersectsVector(ax: Double, ay: Double, bx: Double, by: Double, vec: JsonObject): Boolean {
        when (vec.str("kind")) {
            "polyline" -> {
                val pts = parsePoints(vec["points"])
                if (pts.size < 2) return false
                val closed = (vec["closed"] as? JsonPrimitive)?.booleanOrNull == true
                if (closed && pts.size >= 3) {
                    if (pointInPolygon(pts, ax, ay) || pointInPolygon(pts, bx, by)) return true
                    for (i in pts.indices) {
                        val a = pts[i]
                        val b = pts[(i + 1) % pts.size]
                        if (segmentsIntersect(ax, ay, bx, by, a.first, a.second, b.first, b.second)) return true
                    }
                    return false
                }
                val halfW = vectorStrokeWidth(vec) / 2.0
                for (i in 0 until pts.size - 1) {
                    val p = pts[i]
                    val q = pts[i + 1]
                    if (segmentToSegmentDist(ax, ay, bx, by, p.first, p.second, q.first, q.second) <= halfW + 1e-6) return true
                }
                return false
            }
            "bezier" -> {
                val pts = parsePoints(vec["points"])
                if (pts.size < 2) return false
                val closed = (vec["closed"] as? JsonPrimitive)?.booleanOrNull == true
                val flat = catmullRomFlatten(pts, closed, stepsPerSpan = 16)
                if (closed && flat.size >= 3) {
                    if (pointInPolygon(flat, ax, ay) || pointInPolygon(flat, bx, by)) return true
                    for (i in flat.indices) {
                        val p = flat[i]
                        val q = flat[(i + 1) % flat.size]
                        if (segmentsIntersect(ax, ay, bx, by, p.first, p.second, q.first, q.second)) return true
                    }
                    return false
                }
                val halfW = vectorStrokeWidth(vec) / 2.0
                for (i in 0 until flat.size - 1) {
                    val p = flat[i]
                    val q = flat[i + 1]
                    if (segmentToSegmentDist(ax, ay, bx, by, p.first, p.second, q.first, q.second) <= halfW + 1e-6) return true
                }
                return false
            }
            "polygon" -> {
                val pts = parsePoints(vec["points"])
                if (pts.size < 3) return false
                if (pointInPolygon(pts, ax, ay) || pointInPolygon(pts, bx, by)) return true
                for (i in pts.indices) {
                    val p = pts[i]
                    val q = pts[(i + 1) % pts.size]
                    if (segmentsIntersect(ax, ay, bx, by, p.first, p.second, q.first, q.second)) return true
                }
                return false
            }
            "rect" -> {
                val r = parseRectBounds(vec) ?: return false
                val poly = listOf(r[0] to r[1], r[2] to r[1], r[2] to r[3], r[0] to r[3])
                if (pointInPolygon(poly, ax, ay) || pointInPolygon(poly, bx, by)) return true
                for (i in poly.indices) {
                    val p = poly[i]
                    val q = poly[(i + 1) % poly.size]
                    if (segmentsIntersect(ax, ay, bx, by, p.first, p.second, q.first, q.second)) return true
                }
                return false
            }
            "ellipse" -> {
                val center = vec["center"]?.let(::parsePoint) ?: return false
                val rx = (vec.num("rx") ?: vec.num("radius"))?.takeIf { it > 0.0 } ?: return false
                val ry = (vec.num("ry") ?: vec.num("radius"))?.takeIf { it > 0.0 } ?: return false
                val u0 = (ax - center.first) / rx
                val v0 = (ay - center.second) / ry
                val u1 = (bx - center.first) / rx
                val v1 = (by - center.second) / ry
                return pointToSegmentDist(0.0, 0.0, u0, v0, u1, v1) <= 1.0 + 1e-6
            }
            else -> return false
        }
    }

    fun pointInVector(vec: JsonObject, x: Double, y: Double): Boolean =
        segmentIntersectsVector(x, y, x, y, vec)

    fun pointInFreeZone(zone: JsonObject, x: Double, y: Double): Boolean {
        val poly = parsePoints(zone["polygon"] ?: zone["points"])
        if (poly.size >= 3) return pointInPolygon(poly, x, y)
        parseCircle(zone)?.let { c ->
            return hypot(x - c[0], y - c[1]) <= c[2] + 1e-6
        }
        parseRectBounds(zone)?.let { r ->
            return x in (r[0] - 1e-6)..(r[2] + 1e-6) && y in (r[1] - 1e-6)..(r[3] + 1e-6)
        }
        return false
    }

    fun freeZones(layer: JsonObject): List<FreeZone> =
        (layer["zones"] as? JsonArray).orEmpty().take(MAX_ZONES).mapNotNull { el ->
            val z = el as? JsonObject ?: return@mapNotNull null
            val id = z.str("id") ?: return@mapNotNull null
            val hasGeo = parsePoints(z["polygon"] ?: z["points"]).size >= 3 ||
                parseCircle(z) != null ||
                parseRectBounds(z) != null
            if (!hasGeo) return@mapNotNull null
            FreeZone(id, z.str("label")?.takeIf { it.isNotBlank() } ?: id, z)
        }

    fun zoneOfFree(layer: JsonObject, x: Double, y: Double): FreeZone? =
        freeZones(layer).firstOrNull { pointInFreeZone(it.raw, x, y) }

    /**
     * Returns a point strictly inside [zone]. For polygons, tries the signed-area centroid first and falls back to the
     * midpoint of the longest interior horizontal scanline chord so concave or narrow polygons always land inside.
     */
    fun zoneInteriorPoint(zone: JsonObject, grid: Grid): Pair<Double, Double>? {
        if (!grid.free) {
            val cells = select(grid, zone)?.takeIf { it.isNotEmpty() } ?: return null
            val cx = cells.map { cellCenter(grid, it).first }.average()
            val cy = cells.map { cellCenter(grid, it).second }.average()
            val best = cells.minBy { cell ->
                val (x, y) = cellCenter(grid, cell)
                hypot(x - cx, y - cy)
            }
            return cellCenter(grid, best)
        }
        val poly = parsePoints(zone["polygon"] ?: zone["points"])
        if (poly.size >= 3) {
            return polygonInteriorPoint(poly).let { (x, y) -> grid.clampWorld(x, y) }
        }
        parseCircle(zone)?.let { c -> return grid.clampWorld(c[0], c[1]) }
        parseRectBounds(zone)?.let { r -> return grid.clampWorld((r[0] + r[2]) / 2.0, (r[1] + r[3]) / 2.0) }
        return null
    }

    private fun polygonInteriorPoint(pts: List<Pair<Double, Double>>): Pair<Double, Double> {
        var area2 = 0.0
        var cx = 0.0
        var cy = 0.0
        for (i in pts.indices) {
            val (x0, y0) = pts[i]
            val (x1, y1) = pts[(i + 1) % pts.size]
            val cross = x0 * y1 - x1 * y0
            area2 += cross
            cx += (x0 + x1) * cross
            cy += (y0 + y1) * cross
        }
        val centroid = if (abs(area2) > 1e-6) {
            (cx / (3.0 * area2)) to (cy / (3.0 * area2))
        } else {
            pts.map { it.first }.average() to pts.map { it.second }.average()
        }
        if (pointInPolygon(pts, centroid.first, centroid.second)) {
            // Confirm it is not only touching an outer edge with zero margin when possible
            return centroid
        }
        // Fallback: scanline longest interior horizontal chord midpoint
        val ys = pts.map { it.second }.distinct().sorted()
        val minY = ys.first()
        val maxY = ys.last()
        val minX = pts.minOf { it.first }
        val maxX = pts.maxOf { it.first }
        val midBoxX = (minX + maxX) / 2.0
        val midBoxY = (minY + maxY) / 2.0
        val scanYs = ArrayList<Double>(ys.size + 32)
        for (i in 0 until ys.size - 1) {
            val mid = (ys[i] + ys[i + 1]) / 2.0
            if (mid > ys[i] + 1e-9 && mid < ys[i + 1] - 1e-9) scanYs += mid
        }
        if (maxY > minY + 1e-9) {
            for (k in 1..31) {
                scanYs += minY + (maxY - minY) * k / 32.0
            }
        }
        var bestPt: Pair<Double, Double>? = null
        var bestLen = -1.0
        var bestCenterDist = Double.POSITIVE_INFINITY
        val xs = ArrayList<Double>()
        for (sy in scanYs) {
            xs.clear()
            for (i in pts.indices) {
                val (x1, y1) = pts[i]
                val (x2, y2) = pts[(i + 1) % pts.size]
                if ((y1 > sy) != (y2 > sy)) {
                    xs += x1 + (sy - y1) * (x2 - x1) / (y2 - y1)
                }
            }
            if (xs.size < 2) continue
            xs.sort()
            var k = 0
            while (k + 1 < xs.size) {
                val len = xs[k + 1] - xs[k]
                if (len > 1e-9) {
                    val mx = (xs[k] + xs[k + 1]) / 2.0
                    val d = hypot(mx - midBoxX, sy - midBoxY)
                    if (len > bestLen + 1e-6 || (abs(len - bestLen) <= 1e-6 && d < bestCenterDist)) {
                        bestLen = len
                        bestCenterDist = d
                        bestPt = mx to sy
                    }
                }
                k += 2
            }
        }
        return bestPt ?: pts[0]
    }

    // ---------- edges ----------

    /** Canonical key of the edge between two adjacent cells, at least one inside the grid; null otherwise. */
    fun edgeKey(grid: Grid, a: Cell, b: Cell): String? {
        if (grid.free) return null
        if (!grid.inBounds(a) && !grid.inBounds(b)) return null
        if (!grid.hex) {
            return when {
                a.c == b.c && abs(a.r - b.r) == 1 -> "h:${max(a.r, b.r)}:${a.c}"
                a.r == b.r && abs(a.c - b.c) == 1 -> "v:${a.r}:${max(a.c, b.c)}"
                else -> null
            }
        }
        if (distance(grid, a, b) != 1) return null
        val (lo, hi) = if (a.c < b.c || (a.c == b.c && a.r < b.r)) a to b else b to a
        return "he:${lo.c},${lo.r}|${hi.c},${hi.r}"
    }

    fun cellEdgeKey(grid: Grid, cell: Cell, side: String): String? {
        if (grid.free) return null
        val idx = sides(grid).indexOf(side.trim().uppercase())
        if (idx < 0) return null
        return edgeKey(grid, cell, neighbors(grid, cell)[idx])
    }

    private val SQUARE_KEY = Regex("^(h|v|d1|d2):(-?\\d+):(-?\\d+)$")
    private val HEX_KEY = Regex("^he:(-?\\d+),(-?\\d+)\\|(-?\\d+),(-?\\d+)$")

    /** Normalizes a stored edge key; null when it is malformed, overflows Int, or is outside the grid. */
    fun normalizeEdgeKey(grid: Grid, key: String): String? {
        if (grid.free) return null
        if (!grid.hex) {
            val m = SQUARE_KEY.matchEntire(key) ?: return null
            val r = m.groupValues[2].toIntOrNull() ?: return null
            val c = m.groupValues[3].toIntOrNull() ?: return null
            val ok = when (m.groupValues[1]) {
                "h" -> r in 0..grid.rows && c in 0 until grid.cols
                "v" -> r in 0 until grid.rows && c in 0..grid.cols
                else -> grid.inBounds(c, r)
            }
            return if (ok) "${m.groupValues[1]}:$r:$c" else null
        }
        val m = HEX_KEY.matchEntire(key) ?: return null
        val c1 = m.groupValues[1].toIntOrNull() ?: return null
        val r1 = m.groupValues[2].toIntOrNull() ?: return null
        val c2 = m.groupValues[3].toIntOrNull() ?: return null
        val r2 = m.groupValues[4].toIntOrNull() ?: return null
        return edgeKey(grid, Cell(c1, r1), Cell(c2, r2))
    }

    /** The two cells on either side of a canonical edge (diagonal square keys return null). */
    fun edgeCells(grid: Grid, key: String): Pair<Cell, Cell>? {
        if (grid.free) return null
        if (!grid.hex) {
            val m = SQUARE_KEY.matchEntire(key) ?: return null
            val r = m.groupValues[2].toIntOrNull() ?: return null
            val c = m.groupValues[3].toIntOrNull() ?: return null
            return when (m.groupValues[1]) {
                "h" -> Cell(c, r - 1) to Cell(c, r)
                "v" -> Cell(c - 1, r) to Cell(c, r)
                else -> null
            }
        }
        val m = HEX_KEY.matchEntire(key) ?: return null
        val c1 = m.groupValues[1].toIntOrNull() ?: return null
        val r1 = m.groupValues[2].toIntOrNull() ?: return null
        val c2 = m.groupValues[3].toIntOrNull() ?: return null
        val r2 = m.groupValues[4].toIntOrNull() ?: return null
        return Cell(c1, r1) to Cell(c2, r2)
    }

    private fun diagonalEdgeCell(key: String): Cell? {
        val m = SQUARE_KEY.matchEntire(key) ?: return null
        if (m.groupValues[1] != "d1" && m.groupValues[1] != "d2") return null
        val r = m.groupValues[2].toIntOrNull() ?: return null
        val c = m.groupValues[3].toIntOrNull() ?: return null
        return Cell(c, r)
    }

    /**
     * Resolves an edge reference written by the agent: a canonical key string, or an object
     * `{"key": …}`, `{"between": [[c,r],[c,r]]}`, `{"cell_edge": {"cell": [c,r], "side": "N"}}`.
     */
    fun resolveEdgeRef(grid: Grid, ref: JsonElement): String? = when (ref) {
        is JsonPrimitive -> ref.contentOrNull?.let { normalizeEdgeKey(grid, it.trim()) }
        is JsonObject -> when {
            ref["key"] != null -> resolveEdgeRef(grid, ref["key"]!!)
            ref["between"] != null -> (ref["between"] as? JsonArray)?.let { pair ->
                val a = pair.getOrNull(0)?.let(::parseCell)
                val b = pair.getOrNull(1)?.let(::parseCell)
                if (a != null && b != null) edgeKey(grid, a, b) else null
            }
            ref["cell_edge"] != null -> (ref["cell_edge"] as? JsonObject)?.let { ce ->
                val cell = ce["cell"]?.let(::parseCell)
                val side = ce.str("side")
                if (cell != null && side != null && grid.inBounds(cell)) cellEdgeKey(grid, cell, side) else null
            }
            else -> null
        }
        else -> null
    }

    /** Edges on the boundary of [cells]; with [outerOnly], only those facing the outside (holes ignored). */
    fun regionBorder(grid: Grid, cells: Set<Cell>, outerOnly: Boolean): List<String> {
        val region = cells.filterTo(linkedSetOf()) { grid.inBounds(it) }
        if (region.isEmpty()) return emptyList()
        val outside: Set<Cell>? = if (outerOnly) outsideCells(grid, region) else null
        val out = sortedSetOf<String>()
        for (u in region) {
            for (v in neighbors(grid, u)) {
                if (v in region) continue
                if (outside != null && v !in outside) continue
                edgeKey(grid, u, v)?.let(out::add)
            }
        }
        return out.toList()
    }

    private fun outsideCells(grid: Grid, region: Set<Cell>): Set<Cell> {
        fun inBox(c: Cell) = c.c in -1..grid.cols && c.r in -1..grid.rows
        val seen = hashSetOf<Cell>()
        val queue = ArrayDeque<Cell>()
        for (c in -1..grid.cols) for (r in -1..grid.rows) {
            if (!grid.inBounds(c, r)) Cell(c, r).let { if (seen.add(it)) queue.add(it) }
        }
        while (queue.isNotEmpty()) {
            val u = queue.removeFirst()
            for (v in neighbors(grid, u)) {
                if (!inBox(v) || v in region || !seen.add(v)) continue
                queue.add(v)
            }
        }
        return seen
    }

    // ---------- selections ----------

    fun parseCell(el: JsonElement): Cell? {
        val arr = el as? JsonArray ?: return null
        if (arr.size != 2) return null
        val c = (arr[0] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() } ?: return null
        val r = (arr[1] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() } ?: return null
        return Cell(c.toInt(), r.toInt())
    }

    /**
     * Cells chosen by `cells: [[c,r]…]`, `from`/`to` (offset rectangle) or `disk: {center, radius}`;
     * clipped to the grid. Returns null when the object names no selection.
     */
    fun select(grid: Grid, obj: JsonObject): Set<Cell>? {
        (obj["cells"] as? JsonArray)?.let { arr ->
            return arr.mapNotNull(::parseCell).filterTo(linkedSetOf()) { grid.inBounds(it) }
        }
        val from = obj["from"]?.let(::parseCell)
        val to = obj["to"]?.let(::parseCell)
        if (from != null && to != null) return rect(grid, from, to)
        (obj["disk"] as? JsonObject)?.let { disk ->
            val center = disk["center"]?.let(::parseCell) ?: return emptySet()
            val radius = (disk.num("radius") ?: 0.0).toInt().coerceIn(0, MAX_SIDE)
            val c0 = max(0L, center.c.toLong() - radius - 1L).coerceAtMost(grid.cols.toLong()).toInt()
            val c1 = min((grid.cols - 1).toLong(), center.c.toLong() + radius + 1L).coerceAtLeast(-1L).toInt()
            val r0 = max(0L, center.r.toLong() - radius - 1L).coerceAtMost(grid.rows.toLong()).toInt()
            val r1 = min((grid.rows - 1).toLong(), center.r.toLong() + radius + 1L).coerceAtLeast(-1L).toInt()
            val out = linkedSetOf<Cell>()
            for (c in c0..c1) {
                for (r in r0..r1) {
                    val cell = Cell(c, r)
                    if (distance(grid, center, cell) <= radius) out += cell
                }
            }
            return out
        }
        return null
    }

    fun rect(grid: Grid, a: Cell, b: Cell): Set<Cell> {
        val out = linkedSetOf<Cell>()
        val c0 = max(0, min(a.c, b.c))
        val c1 = min(grid.cols - 1, max(a.c, b.c))
        val r0 = max(0, min(a.r, b.r))
        val r1 = min(grid.rows - 1, max(a.r, b.r))
        for (r in r0..r1) for (c in c0..c1) out += Cell(c, r)
        return out
    }

    // ---------- rasterization ----------

    /** Applies `rules` in order, then the sparse `cells` / `edges` overrides (literal `null` erases). */
    fun rasterize(grid: Grid, layer: JsonObject): Raster {
        if (grid.free) return Raster(emptyMap(), emptyMap(), emptyList())
        val cells = linkedMapOf<Cell, JsonObject>()
        val edges = linkedMapOf<String, JsonObject>()
        val diagnostics = mutableListOf<String>()
        val rules = (layer["rules"] as? JsonArray).orEmpty()
        rules.take(MAX_RULES).forEachIndexed { idx, el ->
            val rule = el as? JsonObject ?: return@forEachIndexed
            when (val op = rule.str("op")) {
                "rect_fill", "cells_fill" -> {
                    val sel = select(grid, rule)
                    if (sel == null) {
                        diagnostics += "rules[$idx]（$op）没有选区"
                        return@forEachIndexed
                    }
                    val style = pick(rule, CELL_STYLE_KEYS)
                    sel.forEach { cells[it] = style }
                }
                "cells_clear" -> select(grid, rule)?.forEach { cells.remove(it) }
                "rect_border", "region_border" -> {
                    val sel = select(grid, rule)
                    if (sel == null) {
                        diagnostics += "rules[$idx]（$op）没有选区"
                        return@forEachIndexed
                    }
                    val outerOnly = op == "rect_border" || (rule["outerOnly"] as? JsonPrimitive)?.booleanOrNull == true
                    val style = pick(rule, EDGE_STYLE_KEYS)
                    regionBorder(grid, sel, outerOnly).forEach { edges[it] = style }
                    (rule["openings"] as? JsonArray)?.forEach { opening ->
                        val o = opening as? JsonObject ?: return@forEach
                        val key = resolveEdgeRef(grid, o)
                        if (key == null) diagnostics += "rules[$idx] 的一个 openings 项找不到对应的边" else edges[key] = pick(o, EDGE_STYLE_KEYS)
                    }
                }
                "edge_line" -> {
                    if (grid.hex) {
                        diagnostics += "rules[$idx]：六边形网格不支持 edge_line，改用 region_border 或 edges"
                        return@forEachIndexed
                    }
                    val a = rule["from"]?.let(::parseCell)
                    val b = rule["to"]?.let(::parseCell)
                    if (a == null || b == null || (a.c != b.c && a.r != b.r)) {
                        diagnostics += "rules[$idx]：edge_line 的 from/to 必须在同一条水平或竖直网格线上"
                        return@forEachIndexed
                    }
                    val style = pick(rule, EDGE_STYLE_KEYS)
                    // Clip to grid bounds BEFORE looping to prevent DoS on huge coordinates (10-19).
                    if (a.r == b.r) {
                        if (a.r in 0..grid.rows) {
                            val cStart = max(0, min(a.c, b.c))
                            val cEnd = min(grid.cols, max(a.c, b.c))
                            for (c in cStart until cEnd) normalizeEdgeKey(grid, "h:${a.r}:$c")?.let { edges[it] = style }
                        }
                    } else {
                        if (a.c in 0..grid.cols) {
                            val rStart = max(0, min(a.r, b.r))
                            val rEnd = min(grid.rows, max(a.r, b.r))
                            for (r in rStart until rEnd) normalizeEdgeKey(grid, "v:$r:${a.c}")?.let { edges[it] = style }
                        }
                    }
                }
                "edge_clear_rect" -> {
                    val sel = select(grid, rule) ?: return@forEachIndexed
                    val hidden = JsonObject(mapOf("preset" to JsonPrimitive("hidden")))
                    for (u in sel) for (v in neighbors(grid, u)) if (v in sel) edgeKey(grid, u, v)?.let { edges[it] = hidden }
                }
                else -> diagnostics += "rules[$idx]：未知 op \"$op\""
            }
        }
        if (rules.size > MAX_RULES) diagnostics += "rules 超过 $MAX_RULES 条，多出的被忽略"
        (layer["cells"] as? JsonObject)?.entries?.take(MAX_CELL_ENTRIES)?.forEach { (key, value) ->
            val cell = parseCellKey(key)?.takeIf { grid.inBounds(it) }
            if (cell == null) {
                diagnostics += "cells 的键 \"$key\" 不在网格内"
                return@forEach
            }
            when (value) {
                is JsonObject -> cells[cell] = JsonObject((cells[cell] ?: JsonObject(emptyMap())) + value)
                else -> cells.remove(cell)
            }
        }
        (layer["edges"] as? JsonObject)?.entries?.take(MAX_EDGE_ENTRIES)?.forEach { (key, value) ->
            val norm = normalizeEdgeKey(grid, key)
            if (norm == null) {
                diagnostics += "edges 的键 \"$key\" 无效或不在网格内"
                return@forEach
            }
            when (value) {
                is JsonObject -> edges[norm] = value
                else -> edges.remove(norm)
            }
        }
        return Raster(cells, edges, diagnostics)
    }

    fun parseCellKey(key: String): Cell? {
        val parts = key.split(',')
        if (parts.size != 2) return null
        val c = parts[0].trim().toIntOrNull() ?: return null
        val r = parts[1].trim().toIntOrNull() ?: return null
        return Cell(c, r)
    }

    private fun pick(obj: JsonObject, keys: List<String>): JsonObject =
        JsonObject(keys.mapNotNull { k -> obj[k]?.takeIf { it !is JsonNull }?.let { k to it } }.toMap())

    fun edgePassable(style: JsonObject): Passable {
        Passable.of(style.str("passable"))?.let { return it }
        style.str("preset")?.let { preset -> EDGE_PRESETS[preset]?.let { return it } }
        val width = style.num("width") ?: 2.0
        return if (width > 0) Passable.BLOCKED else Passable.OPEN
    }

    fun cellBlocked(style: JsonObject?): Boolean =
        style != null && ((style["passable"] as? JsonPrimitive)?.booleanOrNull == false || style.str("pattern") == "crosshatch")

    // ---------- zones & routes ----------

    fun zones(grid: Grid, layer: JsonObject): List<Zone> {
        if (grid.free) return emptyList()
        return (layer["zones"] as? JsonArray).orEmpty().take(MAX_ZONES).mapNotNull { el ->
            val z = el as? JsonObject ?: return@mapNotNull null
            val id = z.str("id") ?: return@mapNotNull null
            val cells = select(grid, z)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            Zone(id, z.str("label")?.takeIf { it.isNotBlank() } ?: id, cells)
        }
    }

    fun zoneOf(zones: List<Zone>, cell: Cell): Zone? = zones.firstOrNull { cell in it.cells }

    /** Cheapest walk from [from] to [to]: walls and locked doors block, low walls cost 2, closed doors pass. */
    fun route(grid: Grid, raster: Raster, from: Cell, to: Cell): RouteResult {
        dijkstra(grid, raster, from, to, allowLocked = false)?.let { return RouteResult.Found(it) }
        return RouteResult.Blocked(byLockedDoor = dijkstra(grid, raster, from, to, allowLocked = true) != null)
    }

    private fun dijkstra(grid: Grid, raster: Raster, from: Cell, to: Cell, allowLocked: Boolean): Route? {
        if (!grid.inBounds(from) || !grid.inBounds(to)) return null
        if (from == to) return Route(listOf(from), 0, 0)
        val dist = HashMap<Cell, Int>()
        val doors = HashMap<Cell, Int>()
        val prev = HashMap<Cell, Cell>()
        val queue = PriorityQueue<Pair<Int, Cell>>(compareBy { it.first })
        dist[from] = 0
        doors[from] = 0
        queue.add(0 to from)
        while (queue.isNotEmpty()) {
            val (d, u) = queue.poll() ?: break
            if (d > (dist[u] ?: Int.MAX_VALUE)) continue
            if (u == to) break
            for (v in neighbors(grid, u)) {
                if (!grid.inBounds(v) || (v != to && cellBlocked(raster.cells[v]))) continue
                val edge = edgeKey(grid, u, v)?.let { raster.edges[it] }
                val passable = edge?.let(::edgePassable) ?: Passable.OPEN
                val step = when (passable) {
                    Passable.OPEN, Passable.DOOR_CLOSED -> 1
                    Passable.SOFT -> 2
                    Passable.DOOR_LOCKED -> if (allowLocked) 1 else continue
                    Passable.BLOCKED -> continue
                }
                val nd = d + step
                if (nd < (dist[v] ?: Int.MAX_VALUE)) {
                    dist[v] = nd
                    prev[v] = u
                    doors[v] = (doors[u] ?: 0) + if (passable == Passable.DOOR_CLOSED || passable == Passable.DOOR_LOCKED) 1 else 0
                    queue.add(nd to v)
                }
            }
        }
        val cost = dist[to] ?: return null
        val path = generateSequence(to) { prev[it] }.toList().asReversed()
        return Route(path, cost, doors[to] ?: 0)
    }

    /** `A1`-style label: column letters (A…Z, AA…), 1-based row. */
    fun coordLabel(cell: Cell): String {
        var n = cell.c.coerceAtLeast(0)
        val sb = StringBuilder()
        do {
            sb.append('A' + n % 26)
            n = n / 26 - 1
        } while (n >= 0)
        return sb.reverse().toString() + (cell.r.coerceAtLeast(0) + 1)
    }

    // ---------- Fog of War ----------

    /** Precompiled grid fog for O(1) cell-set + O(R) primitive rect checks across whole-grid sweeps. */
    internal class CompiledGridFog private constructor(
        val enabled: Boolean,
        val defaultHidden: Boolean,
        private val rects: List<IntArray>,
        private val cells: HashSet<Cell>,
    ) {
        fun isException(cell: Cell): Boolean {
            if (!enabled) return false
            if (cell in cells) return true
            for (i in rects.indices) {
                val rect = rects[i]
                if (cell.c in rect[0]..rect[1] && cell.r in rect[2]..rect[3]) return true
            }
            return false
        }

        fun isRevealed(cell: Cell): Boolean {
            if (!enabled) return true
            val inException = isException(cell)
            return if (defaultHidden) inException else !inException
        }

        companion object {
            private val DISABLED = CompiledGridFog(
                enabled = false,
                defaultHidden = true,
                rects = emptyList(),
                cells = HashSet(0),
            )

            fun compile(fog: JsonObject?): CompiledGridFog {
                if (fog == null || (fog["enabled"] as? JsonPrimitive)?.booleanOrNull != true) return DISABLED
                val defaultHidden = (fog["defaultHidden"] as? JsonPrimitive)?.booleanOrNull ?: true
                val rectKey = if (defaultHidden) "revealedRects" else "hiddenRects"
                val cellKey = if (defaultHidden) "revealedCells" else "hiddenCells"
                val rawRects = fog[rectKey] as? JsonArray
                val rects = if (rawRects.isNullOrEmpty()) {
                    emptyList()
                } else {
                    ArrayList<IntArray>(rawRects.size).apply {
                        for (el in rawRects) {
                            val r = el as? JsonObject ?: continue
                            val from = r["from"]?.let(::parseCell) ?: continue
                            val to = r["to"]?.let(::parseCell) ?: continue
                            add(intArrayOf(min(from.c, to.c), max(from.c, to.c), min(from.r, to.r), max(from.r, to.r)))
                        }
                    }
                }
                val rawCells = fog[cellKey] as? JsonArray
                val cells = if (rawCells.isNullOrEmpty()) {
                    HashSet(0)
                } else {
                    HashSet<Cell>(rawCells.size * 2).apply {
                        for (el in rawCells) {
                            parseCell(el)?.let(::add)
                        }
                    }
                }
                return CompiledGridFog(
                    enabled = true,
                    defaultHidden = defaultHidden,
                    rects = rects,
                    cells = cells,
                )
            }
        }
    }

    private sealed class CompiledFreeShape {
        abstract fun contains(x: Double, y: Double): Boolean

        class Circle(private val cx: Double, private val cy: Double, private val r: Double) : CompiledFreeShape() {
            private val tol = r + 1e-6
            override fun contains(x: Double, y: Double): Boolean =
                abs(x - cx) <= tol && abs(y - cy) <= tol && hypot(x - cx, y - cy) <= tol
        }

        class Rect(private val x0: Double, private val y0: Double, private val x1: Double, private val y1: Double) : CompiledFreeShape() {
            private val minX = x0 - 1e-6
            private val maxX = x1 + 1e-6
            private val minY = y0 - 1e-6
            private val maxY = y1 + 1e-6
            override fun contains(x: Double, y: Double): Boolean = x in minX..maxX && y in minY..maxY
        }

        class Poly(
            private val pts: List<Pair<Double, Double>>,
            private val minX: Double,
            private val maxX: Double,
            private val minY: Double,
            private val maxY: Double,
        ) : CompiledFreeShape() {
            override fun contains(x: Double, y: Double): Boolean =
                x in minX..maxX && y in minY..maxY && pointInPolygon(pts, x, y)
        }

        companion object {
            fun fromPolygon(pts: List<Pair<Double, Double>>): Poly? {
                if (pts.size < 3) return null
                val bounds = computePointsBounds(pts)
                return Poly(pts, bounds[0] - 1e-6, bounds[1] + 1e-6, bounds[2] - 1e-6, bounds[3] + 1e-6)
            }

            fun fromFogShape(shape: JsonObject): CompiledFreeShape? = when (shape.str("kind")) {
                "circle" -> parseCircle(shape)?.let { Circle(it[0], it[1], it[2]) }
                "rect" -> parseRectBounds(shape)?.let { Rect(it[0], it[1], it[2], it[3]) }
                "polygon" -> fromPolygon(parsePoints(shape["points"] ?: shape["polygon"]))
                else -> {
                    val poly = parsePoints(shape["polygon"] ?: shape["points"])
                    when {
                        poly.size >= 3 -> fromPolygon(poly)
                        else -> parseCircle(shape)?.let { Circle(it[0], it[1], it[2]) }
                            ?: parseRectBounds(shape)?.let { Rect(it[0], it[1], it[2], it[3]) }
                    }
                }
            }
        }
    }

    private class CompiledFreeFog private constructor(
        private val enabled: Boolean,
        private val defaultHidden: Boolean,
        private val legacyReveals: List<CompiledFreeShape>,
        private val shapes: List<Pair<CompiledFreeShape, Boolean>>,
    ) {
        fun isRevealed(x: Double, y: Double): Boolean {
            if (!enabled) return true
            for (i in shapes.lastIndex downTo 0) {
                val (shape, reveal) = shapes[i]
                if (shape.contains(x, y)) return reveal
            }
            if (!defaultHidden) return true
            for (i in legacyReveals.indices) {
                if (legacyReveals[i].contains(x, y)) return true
            }
            return false
        }

        companion object {
            private val DISABLED = CompiledFreeFog(false, true, emptyList(), emptyList())

            fun compile(fog: JsonObject?): CompiledFreeFog {
                if (fog == null || (fog["enabled"] as? JsonPrimitive)?.booleanOrNull != true) return DISABLED
                val defaultHidden = (fog["defaultHidden"] as? JsonPrimitive)?.booleanOrNull ?: true
                val legacy = mutableListOf<CompiledFreeShape>()
                (fog["revealedRects"] as? JsonArray)?.forEach { el ->
                    (el as? JsonObject)?.let(::parseRectBounds)?.let {
                        legacy += CompiledFreeShape.Rect(it[0], it[1], it[2], it[3])
                    }
                }
                (fog["revealedPolygons"] as? JsonArray)?.forEach { el ->
                    val pts = when (el) {
                        is JsonObject -> parsePoints(el["points"] ?: el["polygon"])
                        is JsonArray -> parsePoints(el)
                        else -> emptyList()
                    }
                    CompiledFreeShape.fromPolygon(pts)?.let(legacy::add)
                }
                (fog["revealedCircles"] as? JsonArray)?.forEach { el ->
                    (el as? JsonObject)?.let(::parseCircle)?.let {
                        legacy += CompiledFreeShape.Circle(it[0], it[1], it[2])
                    }
                }
                val compiledShapes = mutableListOf<Pair<CompiledFreeShape, Boolean>>()
                (fog["shapes"] as? JsonArray)?.take(MAX_FOG_SHAPES)?.forEach { el ->
                    val s = el as? JsonObject ?: return@forEach
                    val compiled = CompiledFreeShape.fromFogShape(s) ?: return@forEach
                    compiledShapes += compiled to (s.str("op") != "cover")
                }
                return CompiledFreeFog(true, defaultHidden, legacy, compiledShapes)
            }
        }
    }

    private fun computePointsBounds(pts: List<Pair<Double, Double>>): DoubleArray {
        var minX = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        for (i in pts.indices) {
            val (x, y) = pts[i]
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }
        return doubleArrayOf(minX, maxX, minY, maxY)
    }

    fun isCellRevealed(grid: Grid, fog: JsonObject?, cell: Cell): Boolean {
        if (fog == null || (fog["enabled"] as? JsonPrimitive)?.booleanOrNull != true) return true
        val defaultHidden = (fog["defaultHidden"] as? JsonPrimitive)?.booleanOrNull ?: true
        val rectKey = if (defaultHidden) "revealedRects" else "hiddenRects"
        val cellKey = if (defaultHidden) "revealedCells" else "hiddenCells"
        (fog[rectKey] as? JsonArray)?.let { rects ->
            for (el in rects) {
                val r = el as? JsonObject ?: continue
                val from = r["from"]?.let(::parseCell) ?: continue
                val to = r["to"]?.let(::parseCell) ?: continue
                val c0 = min(from.c, to.c)
                val c1 = max(from.c, to.c)
                val r0 = min(from.r, to.r)
                val r1 = max(from.r, to.r)
                if (cell.c in c0..c1 && cell.r in r0..r1) {
                    return defaultHidden
                }
            }
        }
        (fog[cellKey] as? JsonArray)?.let { cells ->
            for (el in cells) {
                if (parseCell(el) == cell) {
                    return defaultHidden
                }
            }
        }
        return !defaultHidden
    }

    /**
     * Packs grid fog exceptions ([exceptionCells] = revealed cells when `defaultHidden=true`, or hidden cells when
     * `defaultHidden=false`) into greedy maximal rectangles (`area >= 2`) plus isolated single cells.
     */
    fun packGridFog(
        grid: Grid,
        exceptionCells: Set<Cell>,
        defaultHidden: Boolean = true,
        enabled: Boolean = true,
    ): JsonObject {
        val byRow = sortedMapOf<Int, MutableList<Int>>()
        for (cell in exceptionCells) {
            if (grid.inBounds(cell)) byRow.getOrPut(cell.r) { mutableListOf() }.add(cell.c)
        }
        // Row horizontal runs -> merge vertically across consecutive rows with identical [c0, c1]
        data class ActiveRect(val c0: Int, val c1: Int, val r0: Int, var r1: Int)
        val finished = mutableListOf<ActiveRect>()
        var active = linkedMapOf<Pair<Int, Int>, ActiveRect>()
        var prevRow = Int.MIN_VALUE

        for ((r, colsRaw) in byRow) {
            if (r != prevRow + 1 && active.isNotEmpty()) {
                finished += active.values
                active = linkedMapOf()
            }
            colsRaw.sort()
            val runs = mutableListOf<Pair<Int, Int>>()
            var i = 0
            while (i < colsRaw.size) {
                val start = colsRaw[i]
                var end = start
                while (i + 1 < colsRaw.size && colsRaw[i + 1] <= end + 1) {
                    i++
                    if (colsRaw[i] > end) end = colsRaw[i]
                }
                runs += start to end
                i++
            }
            val nextActive = linkedMapOf<Pair<Int, Int>, ActiveRect>()
            for (run in runs) {
                val existing = active.remove(run)
                if (existing != null) {
                    existing.r1 = r
                    nextActive[run] = existing
                } else {
                    nextActive[run] = ActiveRect(run.first, run.second, r, r)
                }
            }
            finished += active.values
            active = nextActive
            prevRow = r
        }
        finished += active.values

        val rects = mutableListOf<JsonObject>()
        val singles = mutableListOf<JsonArray>()
        for (rect in finished.sortedWith(compareBy({ it.r0 }, { it.c0 }, { it.r1 }, { it.c1 }))) {
            if (rect.c0 == rect.c1 && rect.r0 == rect.r1) {
                singles += JsonArray(listOf(JsonPrimitive(rect.c0), JsonPrimitive(rect.r0)))
            } else {
                rects += JsonObject(
                    mapOf(
                        "from" to JsonArray(listOf(JsonPrimitive(rect.c0), JsonPrimitive(rect.r0))),
                        "to" to JsonArray(listOf(JsonPrimitive(rect.c1), JsonPrimitive(rect.r1))),
                    ),
                )
            }
        }
        val rectKey = if (defaultHidden) "revealedRects" else "hiddenRects"
        val cellKey = if (defaultHidden) "revealedCells" else "hiddenCells"
        return JsonObject(
            mapOf(
                "enabled" to JsonPrimitive(enabled),
                "defaultHidden" to JsonPrimitive(defaultHidden),
                rectKey to JsonArray(rects),
                cellKey to JsonArray(singles),
            ),
        )
    }

    private fun pointInFogShape(shape: JsonObject, x: Double, y: Double): Boolean {
        return when (shape.str("kind")) {
            "circle" -> parseCircle(shape)?.let { c -> hypot(x - c[0], y - c[1]) <= c[2] + 1e-6 } == true
            "rect" -> parseRectBounds(shape)?.let { r -> x in (r[0] - 1e-6)..(r[2] + 1e-6) && y in (r[1] - 1e-6)..(r[3] + 1e-6) } == true
            "polygon" -> {
                val pts = parsePoints(shape["points"] ?: shape["polygon"])
                pts.size >= 3 && pointInPolygon(pts, x, y)
            }
            else -> pointInFreeZone(shape, x, y)
        }
    }

    /** Free-canvas fog visibility: `defaultHidden` → legacy `revealed*` → ordered `shapes` (last match wins, max 120). */
    fun isPointRevealed(fog: JsonObject?, x: Double, y: Double): Boolean {
        if (fog == null || (fog["enabled"] as? JsonPrimitive)?.booleanOrNull != true) return true
        val defaultHidden = (fog["defaultHidden"] as? JsonPrimitive)?.booleanOrNull ?: true
        var revealed = !defaultHidden

        (fog["revealedRects"] as? JsonArray)?.forEach { el ->
            val r = (el as? JsonObject)?.let(::parseRectBounds) ?: return@forEach
            if (x in (r[0] - 1e-6)..(r[2] + 1e-6) && y in (r[1] - 1e-6)..(r[3] + 1e-6)) revealed = true
        }
        (fog["revealedPolygons"] as? JsonArray)?.forEach { el ->
            val pts = when (el) {
                is JsonObject -> parsePoints(el["points"] ?: el["polygon"])
                is JsonArray -> parsePoints(el)
                else -> emptyList()
            }
            if (pts.size >= 3 && pointInPolygon(pts, x, y)) revealed = true
        }
        (fog["revealedCircles"] as? JsonArray)?.forEach { el ->
            val c = (el as? JsonObject)?.let(::parseCircle) ?: return@forEach
            if (hypot(x - c[0], y - c[1]) <= c[2] + 1e-6) revealed = true
        }
        (fog["shapes"] as? JsonArray)?.take(MAX_FOG_SHAPES)?.forEach { el ->
            val s = el as? JsonObject ?: return@forEach
            if (pointInFogShape(s, x, y)) {
                revealed = s.str("op") != "cover"
            }
        }
        return revealed
    }

    /** Deterministic fingerprint of all active fog configurations across the board; null when no layer has fog on. */
    fun fogFingerprint(snapshot: BoardSnapshot, blobs: Map<String, String>): String? {
        val parts = mutableListOf<String>()
        for (panel in snapshot.panels) {
            if (panel.type != BoardPanelType.COMPONENT) continue
            for (loc in walkPanelV2Maps(panel, blobs::get)) {
                for (layer in layers(loc.node)) {
                    if (!isFogEnabled(layer)) continue
                    val lid = layer.str("id").orEmpty()
                    val fogJson = JsonInstant.encodeToString(JsonElement.serializer(), layer["fog"]!!)
                    parts += "${panel.id}|${if (loc.inDock) "d" else "r"}|${loc.nodePath}|$lid|$fogJson"
                }
            }
        }
        if (parts.isEmpty()) return null
        return boardContentHash(parts.joinToString("\n"))
    }

    /** Validates a layer's `fog` object against schema and hard DoS limits; returns Chinese error message or null. */
    fun validateFog(grid: Grid, fog: JsonObject?): String? {
        if (fog == null) return null
        if (!grid.free) {
            for (rk in listOf("revealedRects", "hiddenRects")) {
                val arr = fog[rk] ?: continue
                if (arr !is JsonArray) return "fog.$rk 必须是数组。"
                if (arr.size > MAX_CELL_ENTRIES) return "fog.$rk 超过 $MAX_CELL_ENTRIES 条上限。"
                for (el in arr) {
                    val o = el as? JsonObject ?: return "fog.$rk 项必须是对象。"
                    if (o["from"]?.let(::parseCell) == null || o["to"]?.let(::parseCell) == null) {
                        return "fog.$rk 项必须包含合法的 from/to 坐标。"
                    }
                }
            }
            for (ck in listOf("revealedCells", "hiddenCells")) {
                val arr = fog[ck] ?: continue
                if (arr !is JsonArray) return "fog.$ck 必须是数组。"
                if (arr.size > MAX_GRID_CELLS) return "fog.$ck 超过 $MAX_GRID_CELLS 个上限。"
                for (el in arr) {
                    if (parseCell(el) == null) return "fog.$ck 项必须是合法的 [列, 行] 坐标。"
                }
            }
            return null
        }
        var totalPts = 0
        fog["shapes"]?.let { raw ->
            if (raw !is JsonArray) return "fog.shapes 必须是数组。"
            if (raw.size > MAX_FOG_SHAPES) return "自由画布迷雾形状最多 $MAX_FOG_SHAPES 个。"
            for ((i, el) in raw.withIndex()) {
                val s = el as? JsonObject ?: return "fog.shapes[$i] 必须是对象。"
                val op = s.str("op")
                if (op != null && op != "reveal" && op != "cover") return "fog.shapes[$i].op 只能是 reveal 或 cover。"
                when (val kind = s.str("kind")) {
                    "circle" -> if (parseCircle(s) == null) return "fog.shapes[$i] 缺少合法的 center/radius。"
                    "rect" -> if (parseRectBounds(s) == null) return "fog.shapes[$i] 缺少合法的矩形范围。"
                    "polygon" -> {
                        val ptsArr = (s["points"] ?: s["polygon"]) as? JsonArray ?: return "fog.shapes[$i] 缺少 points。"
                        if (ptsArr.size < 3 || ptsArr.size > MAX_VECTOR_POINTS) return "fog.shapes[$i] 多边形顶点数须在 3–$MAX_VECTOR_POINTS 之间。"
                        val pts = parsePoints(ptsArr, MAX_VECTOR_POINTS)
                        if (pts.size != ptsArr.size) return "fog.shapes[$i] 含有无效坐标点。"
                        totalPts += pts.size
                    }
                    else -> return "fog.shapes[$i].kind \"$kind\" 无效（可选 circle、rect、polygon）。"
                }
            }
        }
        (fog["revealedPolygons"] as? JsonArray)?.forEach { el ->
            val ptsArr = when (el) {
                is JsonObject -> (el["points"] ?: el["polygon"]) as? JsonArray
                is JsonArray -> el
                else -> null
            } ?: return "fog.revealedPolygons 含无效项。"
            if (ptsArr.size < 3 || ptsArr.size > MAX_VECTOR_POINTS) return "fog.revealedPolygons 顶点数超限。"
            totalPts += ptsArr.size
        }
        if (totalPts > MAX_TOTAL_VECTOR_POINTS) return "迷雾多边形总顶点数超过 $MAX_TOTAL_VECTOR_POINTS 上限。"
        return null
    }

    /**
     * Host-side viewer projection (Ruling 10-1): when `!revealHidden`, strips unrevealed grid cells/rules/interior
     * edges/zones and 0%-revealed `bgImage`, and drops 0%-revealed free vectors/zones before panel JSON leaves host.
     */
    fun projectMapForViewer(panelContent: String, revealHidden: Boolean): String {
        if (revealHidden) return panelContent
        val tree = parseJsonTree(panelContent) ?: return panelContent
        val maps = walkV2Maps(tree, prefix = "r")
        if (maps.none { loc -> layers(loc.node).any(::isFogEnabled) }) return panelContent

        fun projectNode(node: JsonObject): JsonObject {
            val nextLayers = layers(node).map { layer ->
                if (!isFogEnabled(layer)) layer else projectFoggedLayer(layer)
            }
            return JsonObject(node + ("layers" to JsonArray(nextLayers)))
        }

        var current = tree
        for (loc in maps) {
            if (layers(loc.node).any(::isFogEnabled)) {
                current = replaceV2MapAt(current, loc.nodePath, projectNode(loc.node), prefix = "r") ?: current
            }
        }
        return JsonInstant.encodeToString(JsonElement.serializer(), current)
    }

    private fun projectFoggedLayer(layer: JsonObject): JsonObject {
        val grid = parseGrid(layer)
        val fog = layer["fog"] as? JsonObject ?: return layer
        if (!grid.free) {
            val raster = rasterize(grid, layer)
            val compiledFog = CompiledGridFog.compile(fog)
            val revealed = hashSetOf<Cell>()
            for (r in 0 until grid.rows) {
                for (c in 0 until grid.cols) {
                    val cell = Cell(c, r)
                    if (compiledFog.isRevealed(cell)) revealed += cell
                }
            }
            val visibleCells = linkedMapOf<String, JsonElement>()
            for ((cell, style) in raster.cells) {
                if (cell in revealed) visibleCells[cell.key] = style
            }
            val visibleEdges = linkedMapOf<String, JsonElement>()
            for ((key, style) in raster.edges) {
                val pair = edgeCells(grid, key)
                val keep = if (pair != null) {
                    (grid.inBounds(pair.first) && pair.first in revealed) ||
                        (grid.inBounds(pair.second) && pair.second in revealed)
                } else {
                    diagonalEdgeCell(key)?.let { it in revealed } == true
                }
                if (keep) visibleEdges[key] = style
            }
            val visibleZones = (layer["zones"] as? JsonArray).orEmpty().take(MAX_ZONES).mapNotNull { el ->
                val z = el as? JsonObject ?: return@mapNotNull null
                val vis = select(grid, z)?.filter { it in revealed }.orEmpty()
                if (vis.isEmpty()) return@mapNotNull null
                val cleaned = z.toMutableMap()
                cleaned.remove("from")
                cleaned.remove("to")
                cleaned.remove("disk")
                cleaned["cells"] = JsonArray(vis.map { JsonArray(listOf(JsonPrimitive(it.c), JsonPrimitive(it.r))) })
                JsonObject(cleaned)
            }
            val out = layer.toMutableMap()
            out["rules"] = JsonArray(emptyList())
            out["cells"] = JsonObject(visibleCells)
            out["edges"] = JsonObject(visibleEdges)
            out["zones"] = JsonArray(visibleZones)
            if (revealed.isEmpty()) out.remove("bgImage")
            return JsonObject(out)
        }

        // Free canvas projection
        val compiledFog = CompiledFreeFog.compile(fog)
        val fogAnchors = collectFreeFogRevealedAnchors(grid, fog, compiledFog)
        val vectors = (layer["vectors"] as? JsonArray).orEmpty().take(MAX_VECTORS).filter { el ->
            val v = el as? JsonObject ?: return@filter false
            isVectorPartiallyRevealed(v, compiledFog, fogAnchors)
        }
        val zones = (layer["zones"] as? JsonArray).orEmpty().take(MAX_ZONES).mapNotNull { el ->
            val z = el as? JsonObject ?: return@mapNotNull null
            if (!isFreeZonePartiallyRevealed(z, grid, compiledFog, fogAnchors)) return@mapNotNull null
            val labelAnchor = zoneInteriorPoint(z, grid)
            if (labelAnchor != null && !compiledFog.isRevealed(labelAnchor.first, labelAnchor.second) && "label" in z) {
                JsonObject(z.toMutableMap().apply { remove("label") })
            } else {
                z
            }
        }
        val out = layer.toMutableMap()
        out["vectors"] = JsonArray(vectors)
        out["zones"] = JsonArray(zones)
        if (fogAnchors.isEmpty()) out.remove("bgImage")
        return JsonObject(out)
    }

    /** Sample points known to be revealed under [fog], used to detect large vectors/zones containing a small reveal hole. */
    private fun collectFreeFogRevealedAnchors(
        grid: Grid,
        fog: JsonObject,
        compiledFog: CompiledFreeFog,
    ): List<Pair<Double, Double>> {
        val candidates = mutableListOf<Pair<Double, Double>>()
        // Coarse grid over canvas
        val steps = 8
        for (ix in 0..steps) {
            for (iy in 0..steps) {
                candidates += (grid.worldWidth * ix / steps) to (grid.worldHeight * iy / steps)
            }
        }
        fun addShapePoints(s: JsonObject) {
            parseCircle(s)?.let { c ->
                candidates += c[0] to c[1]
                candidates += (c[0] + c[2] * 0.5) to c[1]
                candidates += (c[0] - c[2] * 0.5) to c[1]
                candidates += c[0] to (c[1] + c[2] * 0.5)
                candidates += c[0] to (c[1] - c[2] * 0.5)
            }
            parseRectBounds(s)?.let { r ->
                candidates += ((r[0] + r[2]) / 2.0) to ((r[1] + r[3]) / 2.0)
                candidates += r[0] to r[1]
                candidates += r[2] to r[3]
            }
            val pts = parsePoints(s["points"] ?: s["polygon"])
            if (pts.size >= 3) {
                candidates += polygonInteriorPoint(pts)
                candidates += pts
            }
        }
        (fog["revealedRects"] as? JsonArray)?.mapNotNull { it as? JsonObject }?.forEach(::addShapePoints)
        (fog["revealedCircles"] as? JsonArray)?.mapNotNull { it as? JsonObject }?.forEach(::addShapePoints)
        (fog["revealedPolygons"] as? JsonArray)?.forEach { el ->
            when (el) {
                is JsonObject -> addShapePoints(el)
                is JsonArray -> {
                    val pts = parsePoints(el)
                    if (pts.size >= 3) {
                        candidates += polygonInteriorPoint(pts)
                        candidates += pts
                    }
                }
                else -> Unit
            }
        }
        (fog["shapes"] as? JsonArray)?.take(MAX_FOG_SHAPES)?.mapNotNull { it as? JsonObject }?.forEach(::addShapePoints)
        return candidates.filter { (x, y) -> grid.inWorld(x, y) && compiledFog.isRevealed(x, y) }
    }

    private fun isVectorPartiallyRevealed(
        vec: JsonObject,
        compiledFog: CompiledFreeFog,
        revealedAnchors: List<Pair<Double, Double>>,
    ): Boolean {
        val kind = vec.str("kind")
        when (kind) {
            "polyline", "bezier" -> {
                val pts = parsePoints(vec["points"])
                if (pts.size < 2) return false
                val closed = (vec["closed"] as? JsonPrimitive)?.booleanOrNull == true
                val flat = if (kind == "bezier") catmullRomFlatten(pts, closed, 16) else pts
                val bounds = computePointsBounds(flat)
                if (closed && flat.size >= 3) {
                    val minX = bounds[0] - 1e-6
                    val maxX = bounds[1] + 1e-6
                    val minY = bounds[2] - 1e-6
                    val maxY = bounds[3] + 1e-6
                    for ((x, y) in revealedAnchors) {
                        if (x in minX..maxX && y in minY..maxY && pointInPolygon(flat, x, y)) return true
                    }
                } else {
                    val tol = vectorStrokeWidth(vec) / 2.0 + 1e-6
                    val minX = bounds[0] - tol
                    val maxX = bounds[1] + tol
                    val minY = bounds[2] - tol
                    val maxY = bounds[3] + tol
                    for ((x, y) in revealedAnchors) {
                        if (x !in minX..maxX || y !in minY..maxY) continue
                        for (i in 0 until flat.size - 1) {
                            val p = flat[i]
                            val q = flat[i + 1]
                            if (pointToSegmentDist(x, y, p.first, p.second, q.first, q.second) <= tol) return true
                        }
                    }
                }
                for (pt in flat) {
                    if (compiledFog.isRevealed(pt.first, pt.second)) return true
                }
                for (i in 0 until flat.size - 1) {
                    val mx = (flat[i].first + flat[i + 1].first) / 2.0
                    val my = (flat[i].second + flat[i + 1].second) / 2.0
                    if (compiledFog.isRevealed(mx, my)) return true
                }
                if (closed && flat.size >= 3) {
                    val interior = polygonInteriorPoint(flat)
                    if (compiledFog.isRevealed(interior.first, interior.second)) return true
                }
                return false
            }
            "polygon" -> {
                val pts = parsePoints(vec["points"])
                if (pts.size < 3) return false
                val bounds = computePointsBounds(pts)
                val minX = bounds[0] - 1e-6
                val maxX = bounds[1] + 1e-6
                val minY = bounds[2] - 1e-6
                val maxY = bounds[3] + 1e-6
                for ((x, y) in revealedAnchors) {
                    if (x in minX..maxX && y in minY..maxY && pointInPolygon(pts, x, y)) return true
                }
                for (pt in pts) {
                    if (compiledFog.isRevealed(pt.first, pt.second)) return true
                }
                val interior = polygonInteriorPoint(pts)
                if (compiledFog.isRevealed(interior.first, interior.second)) return true
                for (i in pts.indices) {
                    val a = pts[i]
                    val b = pts[(i + 1) % pts.size]
                    if (compiledFog.isRevealed((a.first + b.first) / 2.0, (a.second + b.second) / 2.0)) return true
                }
                return false
            }
            "rect" -> {
                val r = parseRectBounds(vec) ?: return false
                val minX = r[0] - 1e-6
                val maxX = r[2] + 1e-6
                val minY = r[1] - 1e-6
                val maxY = r[3] + 1e-6
                for ((x, y) in revealedAnchors) {
                    if (x in minX..maxX && y in minY..maxY) return true
                }
                for (ix in 0..2) for (iy in 0..2) {
                    if (compiledFog.isRevealed(r[0] + (r[2] - r[0]) * ix / 2.0, r[1] + (r[3] - r[1]) * iy / 2.0)) return true
                }
                return false
            }
            "ellipse" -> {
                val c = vec["center"]?.let(::parsePoint) ?: return false
                val rx = (vec.num("rx") ?: vec.num("radius"))?.takeIf { it > 0.0 } ?: return false
                val ry = (vec.num("ry") ?: vec.num("radius"))?.takeIf { it > 0.0 } ?: return false
                val padX = rx * (1.0 + 1e-6)
                val padY = ry * (1.0 + 1e-6)
                val minX = c.first - padX
                val maxX = c.first + padX
                val minY = c.second - padY
                val maxY = c.second + padY
                for ((x, y) in revealedAnchors) {
                    if (x in minX..maxX && y in minY..maxY &&
                        hypot((x - c.first) / rx, (y - c.second) / ry) <= 1.0 + 1e-6
                    ) return true
                }
                if (compiledFog.isRevealed(c.first, c.second)) return true
                for (k in 0 until 8) {
                    val ang = k * Math.PI / 4.0
                    val cosA = kotlin.math.cos(ang)
                    val sinA = kotlin.math.sin(ang)
                    if (compiledFog.isRevealed(c.first + rx * cosA, c.second + ry * sinA)) return true
                    if (compiledFog.isRevealed(c.first + 0.5 * rx * cosA, c.second + 0.5 * ry * sinA)) return true
                }
                return false
            }
            else -> return false
        }
    }

    private fun isFreeZonePartiallyRevealed(
        zone: JsonObject,
        grid: Grid,
        compiledFog: CompiledFreeFog,
        revealedAnchors: List<Pair<Double, Double>>,
    ): Boolean {
        val poly = parsePoints(zone["polygon"] ?: zone["points"])
        if (poly.size >= 3) {
            val bounds = computePointsBounds(poly)
            val minX = bounds[0] - 1e-6
            val maxX = bounds[1] + 1e-6
            val minY = bounds[2] - 1e-6
            val maxY = bounds[3] + 1e-6
            for ((x, y) in revealedAnchors) {
                if (x in minX..maxX && y in minY..maxY && pointInPolygon(poly, x, y)) return true
            }
            val (ix, iy) = polygonInteriorPoint(poly)
            val interior = grid.clampWorld(ix, iy)
            if (compiledFog.isRevealed(interior.first, interior.second)) return true
            for (i in poly.indices) {
                val a = poly[i]
                val b = poly[(i + 1) % poly.size]
                if (compiledFog.isRevealed(a.first, a.second)) return true
                if (compiledFog.isRevealed((a.first + b.first) / 2.0, (a.second + b.second) / 2.0)) return true
            }
            return false
        }
        parseCircle(zone)?.let { c ->
            val tol = c[2] + 1e-6
            for ((x, y) in revealedAnchors) {
                if (abs(x - c[0]) <= tol && abs(y - c[1]) <= tol && hypot(x - c[0], y - c[1]) <= tol) return true
            }
            val clamped = grid.clampWorld(c[0], c[1])
            if (compiledFog.isRevealed(clamped.first, clamped.second)) return true
            if (compiledFog.isRevealed(c[0], c[1])) return true
            for (k in 0 until 8) {
                val ang = k * Math.PI / 4.0
                if (compiledFog.isRevealed(c[0] + c[2] * kotlin.math.cos(ang), c[1] + c[2] * kotlin.math.sin(ang))) return true
            }
            return false
        }
        parseRectBounds(zone)?.let { r ->
            val minX = r[0] - 1e-6
            val maxX = r[2] + 1e-6
            val minY = r[1] - 1e-6
            val maxY = r[3] + 1e-6
            for ((x, y) in revealedAnchors) {
                if (x in minX..maxX && y in minY..maxY) return true
            }
            for (ix in 0..2) for (iy in 0..2) {
                if (compiledFog.isRevealed(r[0] + (r[2] - r[0]) * ix / 2.0, r[1] + (r[3] - r[1]) * iy / 2.0)) return true
            }
            return false
        }
        return false
    }

    private fun isHiddenMarkerFlagged(m: JsonObject): Boolean {
        if ((m["hiddenEntity"] as? JsonPrimitive)?.booleanOrNull == true) return true
        if ((m["hiddenItem"] as? JsonPrimitive)?.booleanOrNull == true) return true
        if ((m["hiddenOnly"] as? JsonPrimitive)?.booleanOrNull == true) return true
        val h = m["hidden"] as? JsonPrimitive
        return h != null && !h.isString && h.booleanOrNull == true
    }

    /**
     * Physical fog + entity anti-spoiler state filter across every v2 map's resolved bind paths (Rulings 10-3, 10-10):
     * - Drops fogged markers and markers tied to [omittedEntityIds] (or flagged hidden)
     * - Scopes omitted marker IDs strictly per resolved `markersPath` (no cross-map `u1` collision)
     * - Intersects visibility when multiple maps share one storage path
     * - Drops paths whose endpoints are omitted OR whose `via`/midpoint samples enter unrevealed fog
     * - Clears `current` when it points to an omitted marker
     */
    fun fogFilterState(
        snapshot: BoardSnapshot,
        blobs: Map<String, String>,
        state: JsonObject,
        revealHidden: Boolean,
        omittedEntityIds: Set<String> = emptySet(),
    ): JsonObject {
        if (revealHidden || state.isEmpty()) return state

        data class BoundMap(
            val panelId: String,
            val node: JsonObject,
            val markersPath: List<String>,
            val pathsPath: List<String>,
            val currentPath: List<String>,
        )

        val maps = mutableListOf<BoundMap>()
        for (panel in snapshot.panels) {
            if (panel.type != BoardPanelType.COMPONENT) continue
            for (loc in walkPanelV2Maps(panel, blobs::get)) {
                val node = loc.node
                maps += BoundMap(
                    panelId = panel.id,
                    node = node,
                    markersPath = bindPath(node, panel.id, "markersBind", "markers"),
                    pathsPath = bindPath(node, panel.id, "pathsBind", "paths"),
                    currentPath = bindPath(node, panel.id, "currentBind", "current"),
                )
            }
        }
        if (maps.isEmpty()) return state

        val omittedIdsByMarkersPath = linkedMapOf<List<String>, MutableSet<String>>()
        val omittedIdxByMarkersPath = linkedMapOf<List<String>, MutableSet<Int>>()
        val rawMarkersByPath = linkedMapOf<List<String>, List<JsonElement>>()

        for (bm in maps) {
            val rawArr = rawMarkersByPath.getOrPut(bm.markersPath) {
                (readPath(state, bm.markersPath) as? JsonArray)?.toList().orEmpty()
            }
            if (rawArr.isEmpty()) continue
            val mapLayers = layers(bm.node)
            val layersById = mapLayers.associateBy { it.str("id") }
            val firstLayerId = mapLayers.firstOrNull()?.str("id")
            val gridsById = hashMapOf<String?, Grid>()
            val gridFogsById = hashMapOf<String?, CompiledGridFog>()
            val freeFogsById = hashMapOf<String?, CompiledFreeFog>()
            val idSet = omittedIdsByMarkersPath.getOrPut(bm.markersPath) { linkedSetOf() }
            val idxSet = omittedIdxByMarkersPath.getOrPut(bm.markersPath) { linkedSetOf() }

            rawArr.forEachIndexed { idx, el ->
                val m = el as? JsonObject ?: return@forEachIndexed
                var hide = isHiddenMarkerFlagged(m) || (m.str("entityId")?.let { it in omittedEntityIds } == true)
                if (!hide) {
                    val lid = m.str("layer") ?: firstLayerId
                    val layer = layersById[lid]
                    if (layer != null && isFogEnabled(layer)) {
                        val grid = gridsById.getOrPut(lid) { parseGrid(layer) }
                        val fog = layer["fog"] as? JsonObject
                        hide = if (grid.free) {
                            val pt = markerWorldPoint(grid, m)
                            pt == null || !freeFogsById.getOrPut(lid) { CompiledFreeFog.compile(fog) }.isRevealed(pt.first, pt.second)
                        } else {
                            val cell = markerCell(m)
                            cell == null || !gridFogsById.getOrPut(lid) { CompiledGridFog.compile(fog) }.isRevealed(cell)
                        }
                    }
                }
                if (hide) {
                    idxSet += idx
                    m.str("id")?.let(idSet::add)
                }
            }
        }

        val updates = mutableListOf<Pair<List<String>, JsonElement>>()

        // 1. Update filtered marker arrays
        for ((mPath, rawArr) in rawMarkersByPath) {
            val hiddenIdx = omittedIdxByMarkersPath[mPath]
            if (hiddenIdx.isNullOrEmpty()) continue
            val kept = rawArr.filterIndexed { i, _ -> i !in hiddenIdx }
            updates += mPath to JsonArray(kept)
        }

        // 2. Filter paths per pathsPath across all maps sharing that pathsPath
        val mapsByPathsPath = maps.groupBy { it.pathsPath }
        for ((pPath, boundMaps) in mapsByPathsPath) {
            val rawPaths = (readPath(state, pPath) as? JsonArray) ?: continue
            if (rawPaths.isEmpty()) continue
            var changed = false
            val keptPaths = rawPaths.filter { el ->
                val p = el as? JsonObject ?: return@filter true
                val fromId = p.str("from")
                val toId = p.str("to")
                val drop = boundMaps.any { bm ->
                    val omittedIds = omittedIdsByMarkersPath[bm.markersPath].orEmpty()
                    if ((fromId != null && fromId in omittedIds) || (toId != null && toId in omittedIds)) {
                        return@any true
                    }
                    pathEntersFog(bm.node, rawMarkersByPath[bm.markersPath].orEmpty(), p)
                }
                if (drop) changed = true
                !drop
            }
            if (changed) updates += pPath to JsonArray(keptPaths)
        }

        // 3. Clear current when it points to an omitted marker
        val mapsByCurrentPath = maps.groupBy { it.currentPath }
        for ((cPath, boundMaps) in mapsByCurrentPath) {
            val curId = (readPath(state, cPath) as? JsonPrimitive)?.contentOrNull ?: continue
            val omitted = boundMaps.any { bm -> curId in omittedIdsByMarkersPath[bm.markersPath].orEmpty() }
            if (omitted) updates += cPath to JsonNull
        }

        if (updates.isEmpty()) return state
        return applyPathUpdatesToState(state, updates)
    }

    /**
     * Returns entity IDs that appear on one or more v2 maps in [state] and have **zero** visible markers
     * remaining after fog/hidden filtering (entities with >=1 visible marker anywhere, or with no map markers
     * at all, are not included). Used by player-view standalone exports so fog-occluded enemies/items cannot
     * leak in plaintext export payloads while preserving live-board dossier lookup semantics.
     */
    fun collectFogOnlyHiddenEntityIds(
        snapshot: BoardSnapshot,
        blobs: Map<String, String>,
        state: JsonObject,
        revealHidden: Boolean,
        omittedEntityIds: Set<String> = emptySet(),
    ): Set<String> {
        if (revealHidden || state.isEmpty()) return emptySet()

        val rawMarkersByPath = linkedMapOf<List<String>, List<JsonElement>>()
        val omittedIdxByMarkersPath = linkedMapOf<List<String>, MutableSet<Int>>()

        for (panel in snapshot.panels) {
            if (panel.type != BoardPanelType.COMPONENT) continue
            for (loc in walkPanelV2Maps(panel, blobs::get)) {
                val node = loc.node
                val mPath = bindPath(node, panel.id, "markersBind", "markers")
                val rawArr = rawMarkersByPath.getOrPut(mPath) {
                    (readPath(state, mPath) as? JsonArray)?.toList().orEmpty()
                }
                if (rawArr.isEmpty()) continue
                val mapLayers = layers(node)
                val layersById = mapLayers.associateBy { it.str("id") }
                val firstLayerId = mapLayers.firstOrNull()?.str("id")
                val gridsById = hashMapOf<String?, Grid>()
                val gridFogsById = hashMapOf<String?, CompiledGridFog>()
                val freeFogsById = hashMapOf<String?, CompiledFreeFog>()
                val idxSet = omittedIdxByMarkersPath.getOrPut(mPath) { linkedSetOf() }

                rawArr.forEachIndexed { idx, el ->
                    val m = el as? JsonObject ?: return@forEachIndexed
                    var hide = isHiddenMarkerFlagged(m) || (m.str("entityId")?.let { it in omittedEntityIds } == true)
                    if (!hide) {
                        val lid = m.str("layer") ?: firstLayerId
                        val layer = layersById[lid]
                        if (layer != null && isFogEnabled(layer)) {
                            val grid = gridsById.getOrPut(lid) { parseGrid(layer) }
                            val fog = layer["fog"] as? JsonObject
                            hide = if (grid.free) {
                                val pt = markerWorldPoint(grid, m)
                                pt == null || !freeFogsById.getOrPut(lid) { CompiledFreeFog.compile(fog) }.isRevealed(pt.first, pt.second)
                            } else {
                                val cell = markerCell(m)
                                cell == null || !gridFogsById.getOrPut(lid) { CompiledGridFog.compile(fog) }.isRevealed(cell)
                            }
                        }
                    }
                    if (hide) idxSet += idx
                }
            }
        }
        if (rawMarkersByPath.isEmpty()) return emptySet()

        val hiddenEntityIds = linkedSetOf<String>()
        val visibleEntityIds = linkedSetOf<String>()
        for ((mPath, rawArr) in rawMarkersByPath) {
            val hiddenIdx = omittedIdxByMarkersPath[mPath].orEmpty()
            rawArr.forEachIndexed { idx, el ->
                val eid = (el as? JsonObject)?.str("entityId")?.takeIf { it.isNotBlank() } ?: return@forEachIndexed
                if (idx in hiddenIdx) hiddenEntityIds += eid else visibleEntityIds += eid
            }
        }
        return hiddenEntityIds - visibleEntityIds
    }

    private fun pathEntersFog(node: JsonObject, rawMarkers: List<JsonElement>, path: JsonObject): Boolean {
        val fromId = path.str("from") ?: return false
        val toId = path.str("to") ?: return false
        val markers = rawMarkers.mapNotNull { it as? JsonObject }
        val fromM = markers.firstOrNull { it.str("id") == fromId } ?: return false
        val toM = markers.firstOrNull { it.str("id") == toId } ?: return false
        val fromLid = markerLayer(fromM, node) ?: return false
        val toLid = markerLayer(toM, node) ?: return false
        if (fromLid != toLid) return false
        val layer = layers(node).firstOrNull { it.str("id") == fromLid } ?: return false
        if (!isFogEnabled(layer)) return false
        val grid = parseGrid(layer)
        val fog = layer["fog"] as? JsonObject ?: return false

        if (grid.free) {
            val compiledFog = CompiledFreeFog.compile(fog)
            val pts = mutableListOf<Pair<Double, Double>>()
            pts += markerWorldPoint(grid, fromM) ?: return true
            (path["via"] as? JsonArray)?.take(MAX_VECTOR_POINTS)?.forEach { el ->
                parsePoint(el)?.let(pts::add)
            }
            pts += markerWorldPoint(grid, toM) ?: return true
            val smooth = (path["smooth"] as? JsonPrimitive)?.booleanOrNull == true
            val polyline = if (smooth && pts.size >= 2) catmullRomFlatten(pts, closed = false, stepsPerSpan = 16) else pts
            for (pt in polyline) {
                if (!compiledFog.isRevealed(pt.first, pt.second)) return true
            }
            if (!smooth) {
                for (i in 0 until polyline.size - 1) {
                    val a = polyline[i]
                    val b = polyline[i + 1]
                    val d = hypot(b.first - a.first, b.second - a.second)
                    val steps = max(2, ceil(d / (grid.cellSize * 0.5)).toInt()).coerceAtMost(32)
                    for (s in 1 until steps) {
                        val t = s.toDouble() / steps
                        val x = a.first + (b.first - a.first) * t
                        val y = a.second + (b.second - a.second) * t
                        if (!compiledFog.isRevealed(x, y)) return true
                    }
                }
            }
            return false
        }

        val compiledFog = CompiledGridFog.compile(fog)
        val cells = mutableListOf<Cell>()
        cells += markerCell(fromM) ?: return true
        (path["via"] as? JsonArray)?.take(MAX_VECTOR_POINTS)?.forEach { el ->
            parseCell(el)?.takeIf(grid::inBounds)?.let(cells::add)
        }
        cells += markerCell(toM) ?: return true
        for (c in cells) {
            if (!compiledFog.isRevealed(c)) return true
        }
        for (i in 0 until cells.size - 1) {
            val a = cells[i]
            val b = cells[i + 1]
            val (ax, ay) = cellCenter(grid, a)
            val (bx, by) = cellCenter(grid, b)
            val steps = max(2, distance(grid, a, b) * 2).coerceAtMost(64)
            for (s in 1 until steps) {
                val t = s.toDouble() / steps
                val sc = pointToCell(grid, ax + (bx - ax) * t, ay + (by - ay) * t)
                if (grid.inBounds(sc) && !compiledFog.isRevealed(sc)) return true
            }
        }
        return false
    }

    // ---------- Terrain lock guard helpers (Ruling 10-6) ----------

    fun hasTerrainLockedMap(panel: BoardPanel, readBlob: (String) -> String?): Boolean =
        walkPanelV2Maps(panel, readBlob).any { isTerrainLocked(it.node) }

    fun stripFog(node: JsonObject): JsonObject {
        val rawLayers = node["layers"] as? JsonArray ?: return node
        val stripped = rawLayers.map { el ->
            if (el is JsonObject) JsonObject(el - "fog") else el
        }
        return JsonObject(node + ("layers" to JsonArray(stripped)))
    }

    private fun stripTreeFog(el: JsonElement): JsonElement = when (el) {
        is JsonArray -> JsonArray(el.map(::stripTreeFog))
        is JsonObject -> {
            val base = if (isV2(el)) stripFog(el) else el
            JsonObject(base.mapValues { (_, v) -> stripTreeFog(v) })
        }
        else -> el
    }

    /**
     * Enforces `terrainLocked=true` zero-bypass across BOTH `contentHash` and `dockHash` (Ruling 10-6):
     * rejects `PanelRemove`, `PanelReplace`, `PanelSet(type=FREE)`, and any non-fog structural terrain change,
     * while allowing valid fog updates (within schema & limits), metadata-only edits, and state updates.
     */
    fun verifyTerrainLocksPreserved(
        beforeSnapshot: BoardSnapshot,
        afterSnapshot: BoardSnapshot,
        beforeBlobs: Map<String, String>,
        afterBlobs: Map<String, String>,
        ops: List<BoardOp>,
    ) {
        val lockedPanels = beforeSnapshot.panels.filter { hasTerrainLockedMap(it, beforeBlobs::get) }
        if (lockedPanels.isEmpty()) return
        val lockedIds = lockedPanels.mapTo(hashSetOf()) { it.id }

        for (op in ops) {
            when (op) {
                is BoardOp.PanelRemove -> if (op.id in lockedIds) {
                    throw BoardOpException("面板 \"${op.id}\" 的地图地形已被用户锁定（terrainLocked=true），不能删除；仍可更新单位、迷雾和显示图层。")
                }
                is BoardOp.PanelReplace -> if (op.id in lockedIds) {
                    throw BoardOpException("面板 \"${op.id}\" 的地图地形已被用户锁定（terrainLocked=true），不能替换面板内容；如需修改迷雾请用 board_map_canvas(action=\"fog\")。")
                }
                is BoardOp.PanelSet -> if (op.id in lockedIds && op.type == BoardPanelType.FREE) {
                    throw BoardOpException("面板 \"${op.id}\" 的地图地形已被用户锁定（terrainLocked=true），不能改为自由 HTML 面板。")
                }
                else -> Unit
            }
        }

        val afterById = afterSnapshot.panels.associateBy { it.id }
        for (beforePanel in lockedPanels) {
            val afterPanel = afterById[beforePanel.id]
                ?: throw BoardOpException("面板 \"${beforePanel.id}\" 的地图地形已被用户锁定（terrainLocked=true），不能删除。")
            if (afterPanel.type != BoardPanelType.COMPONENT) {
                throw BoardOpException("面板 \"${beforePanel.id}\" 的地图地形已被用户锁定（terrainLocked=true），不能改为非组件面板。")
            }
            val contentHasLock = beforeBlobs[beforePanel.contentHash]?.let(::parseJsonTree)
                ?.let { walkV2Maps(it, "r", false).any { m -> isTerrainLocked(m.node) } } == true
            if (contentHasLock) {
                verifySlotTerrainLock(beforePanel.id, beforePanel.contentHash, afterPanel.contentHash, beforeBlobs, afterBlobs, "r")
            }
            if (beforePanel.dockHash != null) {
                val dockHasLock = beforeBlobs[beforePanel.dockHash]?.let(::parseJsonTree)
                    ?.let { walkV2Maps(it, "d", true).any { m -> isTerrainLocked(m.node) } } == true
                if (dockHasLock) {
                    val afterDockHash = afterPanel.dockHash
                        ?: throw BoardOpException("面板 \"${beforePanel.id}\" 状态条里的地图地形已被用户锁定（terrainLocked=true），不能清空。")
                    verifySlotTerrainLock(beforePanel.id, beforePanel.dockHash, afterDockHash, beforeBlobs, afterBlobs, "d")
                }
            }
        }
    }

    private fun verifySlotTerrainLock(
        panelId: String,
        beforeHash: String,
        afterHash: String,
        beforeBlobs: Map<String, String>,
        afterBlobs: Map<String, String>,
        prefix: String,
    ) {
        if (beforeHash == afterHash) return
        val beforeTree = beforeBlobs[beforeHash]?.let(::parseJsonTree)
            ?: throw BoardOpException("面板 \"$panelId\" 的地图地形已被用户锁定（terrainLocked=true）。")
        val afterTree = afterBlobs[afterHash]?.let(::parseJsonTree)
            ?: throw BoardOpException("面板 \"$panelId\" 的地图地形已被用户锁定（terrainLocked=true），内容格式无效。")
        if (stripTreeFog(beforeTree) != stripTreeFog(afterTree)) {
            throw BoardOpException("面板 \"$panelId\" 的地图地形已被用户锁定（terrainLocked=true）；不能修改地形、图层或解锁，但仍可更新单位、迷雾和显示图层。")
        }
        // Validate any changed fog stays within schema & hard limits
        val beforeMaps = walkV2Maps(beforeTree, prefix).associateBy { it.nodePath }
        val afterMaps = walkV2Maps(afterTree, prefix)
        for (am in afterMaps) {
            val bm = beforeMaps[am.nodePath] ?: continue
            val beforeLayers = layers(bm.node).associateBy { it.str("id") }
            for (afterLayer in layers(am.node)) {
                val lid = afterLayer.str("id")
                val beforeLayer = beforeLayers[lid]
                if (beforeLayer?.get("fog") != afterLayer["fog"]) {
                    val fogEl = afterLayer["fog"]
                    if (fogEl != null && fogEl !is JsonNull && fogEl !is JsonObject) {
                        throw BoardOpException("面板 \"$panelId\" 图层 \"$lid\" 的 fog 必须是对象。")
                    }
                    val err = validateFog(parseGrid(afterLayer), fogEl as? JsonObject)
                    if (err != null) throw BoardOpException("面板 \"$panelId\" 图层 \"$lid\"：$err")
                }
            }
        }
    }

    // ---------- Orphan `_map_units` explicit cleanup (Ruling 10-7) ----------

    /**
     * Emits explicit `BoardOp.StateMerge` cleanup ops deleting dead `_map_units.<panelId>.<field>` entries after panels
     * are removed or changed content/type/dock. Conservatively keeps any field still referenced by any surviving panel
     * (v1/v2/component/dock or FREE panel mentioning the key). `BoardSnapshot.apply()` remains pure with no side effects.
     */
    fun appendOrphanUnitCleanupOps(
        beforeSnapshot: BoardSnapshot,
        afterSnapshot: BoardSnapshot,
        beforeBlobs: Map<String, String>,
        afterBlobs: Map<String, String>,
    ): List<BoardOp> {
        val store = afterSnapshot.state["_map_units"] as? JsonObject ?: return emptyList()
        if (store.isEmpty()) return emptyList()

        val afterById = afterSnapshot.panels.associateBy { it.id }
        val candidateFieldsByPanel = linkedMapOf<String, MutableSet<String>>()

        for (beforePanel in beforeSnapshot.panels) {
            val afterPanel = afterById[beforePanel.id]
            val changed = afterPanel == null ||
                afterPanel.type != beforePanel.type ||
                afterPanel.contentHash != beforePanel.contentHash ||
                afterPanel.dockHash != beforePanel.dockHash
            if (!changed) continue
            for (loc in walkPanelV2Maps(beforePanel, beforeBlobs::get)) {
                for ((bindKey, field) in UNIT_BIND_FIELDS) {
                    val path = bindPath(loc.node, beforePanel.id, bindKey, field)
                    if (path.size == 3 && path[0] == "_map_units" && path[1] in store) {
                        candidateFieldsByPanel.getOrPut(path[1]) { linkedSetOf() }.add(path[2])
                    }
                }
            }
        }
        if (candidateFieldsByPanel.isEmpty()) return emptyList()

        // Conservatively collect all references from every surviving panel (component body, dock, FREE).
        val liveWholePanels = hashSetOf<String>()
        val liveFieldsByPanel = hashMapOf<String, MutableSet<String>>()
        val candidatePanelIds = candidateFieldsByPanel.keys

        fun markRefPath(rawPath: String) {
            val p = rawPath.trim()
            if (p == "_map_units") {
                liveWholePanels += candidatePanelIds
                return
            }
            if (!p.startsWith("_map_units.")) return
            val rest = p.removePrefix("_map_units.")
            for (cid in candidatePanelIds) {
                when {
                    rest == cid -> liveWholePanels += cid
                    rest.startsWith("$cid.") -> {
                        val sub = rest.removePrefix("$cid.")
                        val field = sub.substringBefore('.')
                        if (field.isNotEmpty()) liveFieldsByPanel.getOrPut(cid) { hashSetOf() }.add(field)
                        else liveWholePanels += cid
                    }
                }
            }
        }

        fun scanComponentTree(el: JsonElement, ownerPanelId: String) {
            when (el) {
                is JsonArray -> el.forEach { scanComponentTree(it, ownerPanelId) }
                is JsonObject -> {
                    if (isV2(el)) {
                        for ((bindKey, field) in UNIT_BIND_FIELDS) {
                            val path = bindPath(el, ownerPanelId, bindKey, field)
                            if (path.isNotEmpty() && path[0] == "_map_units") {
                                when (path.size) {
                                    1 -> liveWholePanels += candidatePanelIds
                                    2 -> if (path[1] in candidatePanelIds) liveWholePanels += path[1]
                                    else -> if (path[1] in candidatePanelIds) {
                                        liveFieldsByPanel.getOrPut(path[1]) { hashSetOf() }.add(path[2])
                                    }
                                }
                            }
                        }
                        return
                    }
                    for ((k, v) in el) {
                        if (v is JsonPrimitive && v.isString) {
                            val s = v.content
                            if (k == "bind" || k.endsWith("Bind") || k.endsWith("Path")) {
                                markRefPath(s)
                            }
                            if ("_map_units" in s) {
                                MUSTACHE_REF.findAll(s).forEach { m -> markRefPath(m.groupValues[1]) }
                            }
                        } else {
                            scanComponentTree(v, ownerPanelId)
                        }
                    }
                }
                else -> Unit
            }
        }

        fun freeTextMentionsPanelKey(text: String, cid: String): Boolean {
            if ("_map_units" !in text) return false
            return Regex("(?<![A-Za-z0-9_-])${Regex.escape(cid)}(?![A-Za-z0-9_-])").containsMatchIn(text)
        }

        for (panel in afterSnapshot.panels) {
            if (panel.type == BoardPanelType.FREE) {
                val texts = listOfNotNull(afterBlobs[panel.contentHash], panel.dockHash?.let(afterBlobs::get))
                for (text in texts) {
                    for (cid in candidatePanelIds) {
                        if (freeTextMentionsPanelKey(text, cid)) liveWholePanels += cid
                    }
                }
            } else {
                afterBlobs[panel.contentHash]?.let(::parseJsonTree)?.let { scanComponentTree(it, panel.id) }
                panel.dockHash?.let(afterBlobs::get)?.let { rawDock ->
                    val dockTree = parseJsonTree(rawDock)
                    if (dockTree != null) {
                        scanComponentTree(dockTree, panel.id)
                    } else {
                        for (cid in candidatePanelIds) if (freeTextMentionsPanelKey(rawDock, cid)) liveWholePanels += cid
                    }
                }
            }
        }

        val panelPatches = linkedMapOf<String, JsonElement>()
        val whollyDeletedPanels = hashSetOf<String>()
        for ((cid, candFields) in candidateFieldsByPanel) {
            if (cid in liveWholePanels) continue
            val entry = store[cid] ?: continue
            val liveFields = liveFieldsByPanel[cid].orEmpty()
            if (entry is JsonObject) {
                val toDelete = candFields.filter { it !in liveFields && it in entry }
                if (toDelete.isEmpty()) continue
                val remainingKeys = entry.keys - toDelete.toSet()
                if (remainingKeys.isEmpty()) {
                    panelPatches[cid] = JsonNull
                    whollyDeletedPanels += cid
                } else {
                    panelPatches[cid] = JsonObject(toDelete.associateWith { JsonNull })
                }
            } else if (liveFields.isEmpty()) {
                panelPatches[cid] = JsonNull
                whollyDeletedPanels += cid
            }
        }
        if (panelPatches.isEmpty()) return emptyList()
        val patch = if ((store.keys - whollyDeletedPanels).isEmpty()) {
            JsonObject(mapOf("_map_units" to JsonNull))
        } else {
            JsonObject(mapOf("_map_units" to JsonObject(panelPatches)))
        }
        return listOf(BoardOp.StateMerge(patch))
    }

    // ---------- units & bind path helpers ----------

    /**
     * State path of a map's markers / paths / layer / current: the node's own `*Bind` when set,
     * otherwise `_map_units.<panelId>.<default>` (structural keys, so panel ids may contain dots).
     */
    fun bindPath(node: JsonObject, panelId: String, bindKey: String, default: String): List<String> =
        resolveBindPath(node, panelId, bindKey, default)

    fun resolveBindPath(node: JsonObject, panelId: String, bindKey: String, default: String): List<String> {
        val raw = node.str(bindKey)?.trim()?.takeIf { it.isNotEmpty() } ?: return listOf("_map_units", panelId, default)
        val parts = raw.split('.')
        if (parts.any { it.isEmpty() || it in BoardIdentifiers.RESERVED_JS_KEYS }) {
            return listOf("_map_units", panelId, default)
        }
        return parts
    }

    fun usesDefaultUnits(node: JsonObject): Boolean =
        listOf("markersBind", "pathsBind", "layerBind", "currentBind").none { node.str(it)?.isNotBlank() == true }

    fun readPath(root: JsonObject, path: List<String>): JsonElement? {
        var cur: JsonElement = root
        for (part in path) {
            cur = when (cur) {
                is JsonObject -> cur[part] ?: return null
                is JsonArray -> part.toIntOrNull()?.let { cur.getOrNull(it) } ?: return null
                else -> return null
            }
        }
        return cur
    }

    /**
     * Builds an RFC 7386 `state.merge` patch that sets [path] inside [root] to [value].
     * When [path] traverses any `JsonArray`, clones that array and updates the addressed element in place
     * rather than clobbering the array into a `JsonObject` (Ruling 10-3). Throws [BoardOpException] on invalid paths.
     */
    fun patchAtPath(root: JsonObject, path: List<String>, value: JsonElement): JsonObject {
        if (path.isEmpty() || path.any { it.isEmpty() || it in BoardIdentifiers.RESERVED_JS_KEYS }) {
            throw BoardOpException("无效的状态绑定路径。")
        }
        var cur: JsonElement? = root
        var firstArrayParentDepth = -1
        for (i in 0 until path.size - 1) {
            val seg = path[i]
            cur = when (cur) {
                is JsonObject -> cur[seg]
                is JsonArray -> {
                    val idx = seg.toIntOrNull()
                    if (idx == null || idx !in cur.indices) {
                        throw BoardOpException("状态路径 \"${path.joinToString(".")}\" 的数组下标 \"$seg\" 无效。")
                    }
                    cur[idx]
                }
                null, JsonNull -> null
                else -> throw BoardOpException("状态路径 \"${path.joinToString(".")}\" 中间节点不是对象或数组。")
            }
            if (cur is JsonArray && firstArrayParentDepth < 0) {
                firstArrayParentDepth = i
            }
        }
        if (firstArrayParentDepth < 0) {
            // Validate final parent is not a primitive
            if (cur != null && cur !is JsonNull && cur !is JsonObject) {
                throw BoardOpException("状态路径 \"${path.joinToString(".")}\" 无法写入非对象节点。")
            }
            return path.dropLast(1).foldRight(JsonObject(mapOf(path.last() to value))) { key, acc ->
                JsonObject(mapOf(key to acc))
            }
        }
        val arrayPath = path.subList(0, firstArrayParentDepth + 1)
        val existingArray = readPath(root, arrayPath) as? JsonArray
            ?: throw BoardOpException("状态路径 \"${path.joinToString(".")}\" 缺少目标数组。")
        val updatedArray = setInsideElement(existingArray, path.subList(firstArrayParentDepth + 1, path.size), value, path)
        return arrayPath.dropLast(1).foldRight(JsonObject(mapOf(arrayPath.last() to updatedArray))) { key, acc ->
            JsonObject(mapOf(key to acc))
        }
    }

    private fun setInsideElement(
        current: JsonElement?,
        remaining: List<String>,
        value: JsonElement,
        fullPath: List<String>,
    ): JsonElement {
        if (remaining.isEmpty()) return value
        val head = remaining.first()
        val tail = remaining.drop(1)
        return when (current) {
            is JsonArray -> {
                val idx = head.toIntOrNull()
                if (idx == null || idx !in current.indices) {
                    throw BoardOpException("状态路径 \"${fullPath.joinToString(".")}\" 的数组下标 \"$head\" 超界或无效。")
                }
                val copy = current.toMutableList()
                copy[idx] = setInsideElement(current[idx], tail, value, fullPath)
                JsonArray(copy)
            }
            is JsonObject, null, JsonNull -> {
                val base = (current as? JsonObject)?.toMutableMap() ?: linkedMapOf()
                if (tail.isEmpty()) {
                    if (value is JsonNull) base.remove(head) else base[head] = value
                } else {
                    base[head] = setInsideElement(base[head], tail, value, fullPath)
                }
                JsonObject(base)
            }
            else -> throw BoardOpException("状态路径 \"${fullPath.joinToString(".")}\" 中间节点不是对象或数组。")
        }
    }

    /** Combines multiple path updates against [root] safely even when two paths share a parent `JsonArray`. */
    fun patchAtPaths(root: JsonObject, updates: List<Pair<List<String>, JsonElement>>): JsonObject {
        var working = root
        var combined = JsonObject(emptyMap())
        for ((path, value) in updates) {
            val step = patchAtPath(working, path, value)
            working = working.mergePatch(step)
            combined = mergePatchObjects(combined, step)
        }
        return combined
    }

    private fun applyPathUpdatesToState(root: JsonObject, updates: List<Pair<List<String>, JsonElement>>): JsonObject {
        var working = root
        for ((path, value) in updates) {
            val step = patchAtPath(working, path, value)
            working = working.mergePatch(step)
        }
        return working
    }

    private fun mergePatchObjects(a: JsonObject, b: JsonObject): JsonObject {
        val out = a.toMutableMap()
        for ((k, v) in b) {
            val prev = out[k]
            out[k] = if (prev is JsonObject && v is JsonObject) mergePatchObjects(prev, v) else v
        }
        return JsonObject(out)
    }

    fun markers(node: JsonObject, panelId: String, state: JsonObject): List<JsonObject> =
        (readPath(state, bindPath(node, panelId, "markersBind", "markers")) as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

    fun markerCell(m: JsonObject): Cell? {
        val c = m.num("col") ?: return null
        val r = m.num("row") ?: return null
        return Cell(c.toInt(), r.toInt())
    }

    /**
     * World/canvas coordinate of marker [m]. On `free` prefers `(x, y)` with legacy fallback from `(col, row, offsetX,
     * offsetY)`. On `square`/`hex` computes from `(col, row, offsetX, offsetY)` matching `board-map.js` `markerPoint`.
     */
    fun markerWorldPoint(grid: Grid, m: JsonObject): Pair<Double, Double>? {
        if (grid.free) {
            val x = m.num("x")
            val y = m.num("y")
            if (x != null && y != null) return x to y
            val c = m.num("col") ?: return null
            val r = m.num("row") ?: return null
            val ox = (m.num("offsetX") ?: 0.0).coerceIn(-0.45, 0.45)
            val oy = (m.num("offsetY") ?: 0.0).coerceIn(-0.45, 0.45)
            return ((c + 0.5 + ox) * grid.cellSize) to ((r + 0.5 + oy) * grid.cellHeight)
        }
        val cell = markerCell(m) ?: return null
        val (cx, cy) = cellCenter(grid, cell)
        val ox = (m.num("offsetX") ?: 0.0).coerceIn(-0.45, 0.45)
        val oy = (m.num("offsetY") ?: 0.0).coerceIn(-0.45, 0.45)
        val sx = if (grid.hex) grid.cellSize + grid.gap else grid.cellSize
        val sy = if (grid.hex) grid.cellSize + grid.gap else grid.cellHeight
        return (cx + ox * sx) to (cy + oy * sy)
    }

    fun unitName(m: JsonObject, entities: JsonObject?): String =
        m.str("label")?.takeIf { it.isNotBlank() }
            ?: m.str("entityId")?.let { (entities?.get(it) as? JsonObject)?.str("name") }
            ?: m.str("id").orEmpty()

    /** Layer id a marker is on (markers without one belong to the first layer). */
    fun markerLayer(m: JsonObject, node: JsonObject): String? = m.str("layer") ?: layers(node).firstOrNull()?.str("id")

    fun activeLayer(node: JsonObject, panelId: String, state: JsonObject): JsonObject? {
        val all = layers(node)
        val bound = (readPath(state, bindPath(node, panelId, "layerBind", "layer")) as? JsonPrimitive)?.contentOrNull
        return all.firstOrNull { it.str("id") == bound } ?: all.firstOrNull()
    }

    /** Validates optional `childMap` on a marker or entity (safe layerId string or `{panelId?, layerId?}`). */
    fun validateChildMap(value: JsonElement, where: String) {
        when (value) {
            JsonNull -> return
            is JsonPrimitive -> {
                if (!value.isString) throw BoardOpException("$where 的 childMap 必须是图层 id 字符串或 {panelId?, layerId} 对象。")
                val s = value.content.trim()
                if (s.isNotEmpty() && !BoardIdentifiers.isSafeAssetId(s)) {
                    throw BoardOpException("$where 的 childMap \"$s\" 包含非法字符。")
                }
            }
            is JsonObject -> {
                val pid = value["panelId"]
                val lid = value["layerId"]
                val pStr = when (pid) {
                    null, JsonNull -> null
                    is JsonPrimitive -> pid.takeIf { it.isString }?.content?.trim()
                        ?: throw BoardOpException("$where 的 childMap.panelId 必须是字符串。")
                    else -> throw BoardOpException("$where 的 childMap.panelId 必须是字符串。")
                }
                val lStr = when (lid) {
                    null, JsonNull -> null
                    is JsonPrimitive -> lid.takeIf { it.isString }?.content?.trim()
                        ?: throw BoardOpException("$where 的 childMap.layerId 必须是字符串。")
                    else -> throw BoardOpException("$where 的 childMap.layerId 必须是字符串。")
                }
                if (pStr.isNullOrEmpty() && lStr.isNullOrEmpty()) {
                    throw BoardOpException("$where 的 childMap 对象至少要包含 panelId 或 layerId。")
                }
                if (!pStr.isNullOrEmpty() && !BoardIdentifiers.isSafeAssetId(pStr)) {
                    throw BoardOpException("$where 的 childMap.panelId \"$pStr\" 无效。")
                }
                if (!lStr.isNullOrEmpty() && !BoardIdentifiers.isSafeAssetId(lStr)) {
                    throw BoardOpException("$where 的 childMap.layerId \"$lStr\" 无效。")
                }
            }
            else -> throw BoardOpException("$where 的 childMap 必须是图层 id 字符串或 {panelId?, layerId} 对象。")
        }
    }

    /** Validates free-canvas `vectors` array against limits, geometry, and safe CSS. Returns Chinese error or null. */
    fun validateVectors(vectors: JsonArray): String? {
        if (vectors.size > MAX_VECTORS) return "自由画布图元最多 $MAX_VECTORS 个。"
        var totalPts = 0
        for ((idx, el) in vectors.withIndex()) {
            val v = el as? JsonObject ?: return "vectors[$idx] 必须是对象。"
            val kind = v.str("kind")
            if (kind !in VECTOR_KINDS) return "vectors[$idx].kind \"$kind\" 无效（可选 ${VECTOR_KINDS.joinToString("、")}）。"
            v.str("id")?.let { vid ->
                if (!BoardIdentifiers.isSafeEntityId(vid)) return "vectors[$idx].id \"$vid\" 无效。"
            }
            v.str("fill")?.let { fill ->
                if (fill !in FILL_TOKENS && !BoardSafeCss.isValidValue(fill)) return "vectors[$idx] 的 fill \"$fill\" 无效。"
            }
            v.str("stroke")?.let { stroke ->
                if (!BoardSafeCss.isValidValue(stroke)) return "vectors[$idx] 的 stroke 未通过安全 CSS 检查。"
            }
            v.str("color")?.let { color ->
                if (!BoardSafeCss.isValidValue(color)) return "vectors[$idx] 的 color 未通过安全 CSS 检查。"
            }
            v.str("pattern")?.let { pat ->
                if (pat !in PATTERNS) return "vectors[$idx] 的 pattern \"$pat\" 无效。"
            }
            v.str("borderPreset")?.let { bp ->
                if (bp !in EDGE_PRESETS) return "vectors[$idx] 的 borderPreset \"$bp\" 无效。"
            }
            v.str("passable")?.let { pass ->
                if (Passable.of(pass) == null) return "vectors[$idx] 的 passable \"$pass\" 无效。"
            }
            when (kind) {
                "polygon", "polyline", "bezier" -> {
                    val ptsArr = v["points"] as? JsonArray ?: return "vectors[$idx] 缺少 points 数组。"
                    val minPts = if (kind == "polygon") 3 else 2
                    if (ptsArr.size < minPts || ptsArr.size > MAX_VECTOR_POINTS) {
                        return "vectors[$idx] 的 points 数量须在 $minPts–$MAX_VECTOR_POINTS 之间。"
                    }
                    val pts = parsePoints(ptsArr, MAX_VECTOR_POINTS)
                    if (pts.size != ptsArr.size) return "vectors[$idx] 的 points 含无效坐标。"
                    totalPts += pts.size
                }
                "rect" -> if (parseRectBounds(v) == null) return "vectors[$idx] 缺少合法的矩形范围（x/y/width/height 或 from/to）。"
                "ellipse" -> {
                    val c = v["center"]?.let(::parsePoint)
                    val rx = (v.num("rx") ?: v.num("radius"))?.takeIf { it > 0.0 }
                    val ry = (v.num("ry") ?: v.num("radius"))?.takeIf { it > 0.0 }
                    if (c == null || rx == null || ry == null) return "vectors[$idx] 缺少合法的椭圆 center/rx/ry。"
                }
            }
        }
        if (totalPts > MAX_TOTAL_VECTOR_POINTS) {
            return "图层矢量图元总顶点数（$totalPts）超过 $MAX_TOTAL_VECTOR_POINTS 上限。"
        }
        return null
    }

    // ---------- Host-side Editor Save Compiler (Rulings 10-4, 10-9, 10-12, 10-19) ----------

    fun compileEditorSave(
        baseSnapshot: BoardSnapshot?,
        baseBlobs: Map<String, String>,
        currentSnapshot: BoardSnapshot,
        currentBlobs: Map<String, String>,
        availableAssets: Set<String>,
        availableIcons: Map<String, Set<String>>,
        req: MapEditSaveRequest,
    ): MapEditSaveOutcome {
        val curPanel = currentSnapshot.panels.firstOrNull { it.id == req.panelId }
            ?: return MapEditSaveOutcome.Conflict("面板 \"${req.panelId}\" 已被删除。")
        if (curPanel.type != BoardPanelType.COMPONENT) {
            return MapEditSaveOutcome.Conflict("面板 \"${req.panelId}\" 已不再是组件面板。")
        }
        val inDock = req.nodePath == "d" || req.nodePath.startsWith("d.")
        val prefix = if (inDock) "d" else "r"
        val curHash = if (inDock) curPanel.dockHash else curPanel.contentHash
        val curTree = curHash?.let(currentBlobs::get)?.let(::parseJsonTree)
            ?: return MapEditSaveOutcome.Conflict("面板 \"${req.panelId}\" 内容无法解析。")
        val curMap = walkV2Maps(curTree, prefix, inDock).firstOrNull { it.nodePath == req.nodePath }
            ?: return MapEditSaveOutcome.Conflict("地图节点已被移动或删除。")
        val curLayer = layers(curMap.node).firstOrNull { it.str("id") == req.layerId }
            ?: return MapEditSaveOutcome.Conflict("图层 \"${req.layerId}\" 已被删除或重命名。")

        val markersPath = bindPath(curMap.node, req.panelId, "markersBind", "markers")
        val pathsPath = bindPath(curMap.node, req.panelId, "pathsBind", "paths")
        val currentPath = bindPath(curMap.node, req.panelId, "currentBind", "current")
        val curMarkers = (readPath(currentSnapshot.state, markersPath) as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        val curPaths = (readPath(currentSnapshot.state, pathsPath) as? JsonArray).orEmpty()
        val curCurrent = (readPath(currentSnapshot.state, currentPath) as? JsonPrimitive)?.contentOrNull
        val oldGrid = parseGrid(curLayer)
        val switchingCoordinates = req.terrainChanged && req.layer?.let { parseGrid(it).free != oldGrid.free } == true

        // Disjoint rebase / conflict detection against baseSnapshot
        if (baseSnapshot != null && !req.forceOverwrite) {
            val basePanel = baseSnapshot.panels.firstOrNull { it.id == req.panelId }
                ?: return MapEditSaveOutcome.Conflict("基线面板 \"${req.panelId}\" 不存在，请确认是否覆盖。")
            val baseHash = if (inDock) basePanel.dockHash else basePanel.contentHash
            val baseTree = baseHash?.let(baseBlobs::get)?.let(::parseJsonTree)
                ?: return MapEditSaveOutcome.Conflict("基线地图内容不可用，请确认是否覆盖。")
            val baseMap = walkV2Maps(baseTree, prefix, inDock).firstOrNull { it.nodePath == req.nodePath }
                ?: return MapEditSaveOutcome.Conflict("基线地图节点位置已变更，请确认是否覆盖。")
            val baseLayer = layers(baseMap.node).firstOrNull { it.str("id") == req.layerId }
                ?: return MapEditSaveOutcome.Conflict("基线图层 \"${req.layerId}\" 已变更，请确认是否覆盖。")

            val concurrentTerrainChanged = JsonObject(baseLayer - "fog") != JsonObject(curLayer - "fog")
            val concurrentFogChanged = baseLayer["fog"] != curLayer["fog"]
            val concurrentLockChanged = baseMap.node["terrainLocked"] != curMap.node["terrainLocked"]
            if (req.terrainChanged && concurrentTerrainChanged) {
                return MapEditSaveOutcome.Conflict("该图层地形在你编辑期间已被其他修订修改，是否强制覆盖？")
            }
            if ((req.fogChanged || switchingCoordinates) && concurrentFogChanged) {
                return MapEditSaveOutcome.Conflict("该图层迷雾在你编辑期间已被其他修订修改，是否强制覆盖？")
            }
            if (req.terrainLockedChanged && concurrentLockChanged) {
                return MapEditSaveOutcome.Conflict("地形锁状态已被并发修改，是否强制覆盖？")
            }
            if (req.unitsChanged && !req.terrainChanged && parseGrid(baseLayer).free != parseGrid(curLayer).free) {
                return MapEditSaveOutcome.Conflict("图层画布形态（网格/自由画布）已被并发修改，是否强制覆盖？")
            }
            if (req.unitsChanged || req.currentChanged || switchingCoordinates) {
                val baseMarkersPath = bindPath(baseMap.node, req.panelId, "markersBind", "markers")
                val basePathsPath = bindPath(baseMap.node, req.panelId, "pathsBind", "paths")
                val baseCurrentPath = bindPath(baseMap.node, req.panelId, "currentBind", "current")
                if (baseMarkersPath != markersPath || basePathsPath != pathsPath || baseCurrentPath != currentPath) {
                    return MapEditSaveOutcome.Conflict("单位绑定路径已被并发修改，是否强制覆盖？")
                }
                val baseMarkers = (readPath(baseSnapshot.state, markersPath) as? JsonArray)
                    ?.mapNotNull { it as? JsonObject }?.associateBy { it.str("id") }.orEmpty()
                val curMarkerById = curMarkers.associateBy { it.str("id") }
                for (patch in req.unitPatches) {
                    val uid = patch.str("id") ?: continue
                    if (curMarkerById[uid] != baseMarkers[uid]) {
                        return MapEditSaveOutcome.Conflict("单位 \"$uid\" 已被并发修改，是否强制覆盖？")
                    }
                }
                for (rid in req.unitRemoves) {
                    val c = curMarkerById[rid]
                    if (c != null && c != baseMarkers[rid]) {
                        return MapEditSaveOutcome.Conflict("单位 \"$rid\" 已被并发修改，无法静默删除。")
                    }
                }
                val baseCurrent = (readPath(baseSnapshot.state, currentPath) as? JsonPrimitive)?.contentOrNull
                if (req.currentChanged && curCurrent != baseCurrent) {
                    return MapEditSaveOutcome.Conflict("焦点单位已被并发修改，是否强制覆盖？")
                }
            }
        }

        if (!req.terrainChanged && !req.fogChanged && !req.terrainLockedChanged &&
            !req.unitsChanged && !req.currentChanged &&
            req.unitPatches.isEmpty() && req.unitCreates.isEmpty() && req.unitRemoves.isEmpty()
        ) {
            return MapEditSaveOutcome.Applied(emptyList())
        }

        var mergedLayer = curLayer
        var nextGrid = oldGrid
        var panelOp: BoardOp.PanelSet? = null
        var nextNode = curMap.node

        if (req.terrainChanged || req.fogChanged || req.terrainLockedChanged) {
            if (req.terrainChanged) {
                val incoming = req.layer ?: return MapEditSaveOutcome.Rejected("缺少要保存的图层数据。")
                val nextMap = incoming.toMutableMap()
                nextMap["id"] = JsonPrimitive(req.layerId)
                if (!req.fogChanged) {
                    val existingFog = curLayer["fog"]
                    if (existingFog != null) nextMap["fog"] = existingFog else nextMap.remove("fog")
                }
                mergedLayer = JsonObject(nextMap)
            } else if (req.fogChanged) {
                val incoming = req.layer ?: return MapEditSaveOutcome.Rejected("缺少要保存的迷雾数据。")
                val nextMap = curLayer.toMutableMap()
                val incomingFog = incoming["fog"]
                if (incomingFog != null && incomingFog !is JsonNull) nextMap["fog"] = incomingFog else nextMap.remove("fog")
                mergedLayer = JsonObject(nextMap)
            }

            if (req.terrainChanged || req.fogChanged) {
                val validated = validateAndNormalizeEditorLayer(mergedLayer, curLayer, availableAssets, req.fogChanged)
                    ?: return MapEditSaveOutcome.Rejected("图层校验失败。")
                if (validated.second != null) return MapEditSaveOutcome.Rejected(validated.second!!)
                mergedLayer = validated.first
                nextGrid = parseGrid(mergedLayer)
            }

            val updatedLayers = layers(curMap.node).map { if (it.str("id") == req.layerId) mergedLayer else it }
            val nodeMap = curMap.node.toMutableMap()
            nodeMap["layers"] = JsonArray(updatedLayers)
            if (req.terrainLockedChanged) {
                nodeMap["terrainLocked"] = JsonPrimitive(req.terrainLocked == true)
            }
            nextNode = JsonObject(nodeMap)
            val replacedTree = replaceV2MapAt(curTree, req.nodePath, nextNode, prefix)
                ?: return MapEditSaveOutcome.Conflict("无法写回目标地图节点。")
            val newContent = JsonInstant.encodeToString(JsonElement.serializer(), replacedTree)
            if (newContent.toByteArray().size > BoardLimits.PANEL_BYTES) {
                return MapEditSaveOutcome.Rejected("地图面板会超过 ${BoardLimits.PANEL_BYTES / 1024} KB 上限。")
            }
            panelOp = if (inDock) {
                BoardOp.PanelSet(id = req.panelId, dock = newContent)
            } else {
                BoardOp.PanelSet(id = req.panelId, content = newContent)
            }
        }

        // Unit compilation against true unfiltered state
        val layersById = layers(nextNode).associateBy { it.str("id") }
        val firstLayerId = layers(nextNode).firstOrNull()?.str("id")
        val markers = curMarkers.toMutableList()
        val conversionGrid = if (switchingCoordinates) {
            // Grid spacing can be edited before or after crossing into world coordinates.
            val basis = req.conversionGrid?.let(::parseGrid) ?: if (nextGrid.free) oldGrid else nextGrid
            if (basis.free) return MapEditSaveOutcome.Rejected("坐标转换缺少有效网格。")
            basis
        } else null
        val worldScale = req.conversionGrid?.num("worldScale") ?: 1.0
        if (conversionGrid != null && worldScale != 1.0) {
            val (w, h) = canvasSize(conversionGrid)
            val (left, top, right, bottom) = conversionGrid.pad
            val expected = min(1.0, MAX_WORLD / max(w - left - right, h - top - bottom))
            if (worldScale <= 0 || abs(worldScale - expected) > 1e-8) {
                return MapEditSaveOutcome.Rejected("地图缩放比例与网格尺寸不一致。")
            }
        }
        var markersDirty = false
        val gridChanged = req.terrainChanged && (
            nextGrid.free != oldGrid.free ||
                nextGrid.hex != oldGrid.hex ||
                nextGrid.cols != oldGrid.cols ||
                nextGrid.rows != oldGrid.rows ||
                nextGrid.worldWidth != oldGrid.worldWidth ||
                nextGrid.worldHeight != oldGrid.worldHeight
            )

        if (gridChanged) {
            val patchedPositions = req.unitPatches.mapNotNullTo(hashSetOf()) { patch ->
                val positioned = if (nextGrid.free) patch.num("x") != null && patch.num("y") != null else markerCell(patch) != null
                if (positioned) patch.str("id") else null
            }
            for (i in markers.indices) {
                val m = markers[i]
                val lid = m.str("layer") ?: firstLayerId
                if (lid != req.layerId) continue
                if (conversionGrid != null) {
                    val id = m.str("id")
                    if (id in req.unitRemoves || id in patchedPositions) continue
                    markers[i] = convertEditorMarker(m, oldGrid, nextGrid, conversionGrid, worldScale, req.layerId)
                        ?: return MapEditSaveOutcome.Rejected("无法原样保留标注位置，请调整地图尺寸或网格设置。")
                } else {
                    markers[i] = convertMarkerCoordinates(m, oldGrid, nextGrid, req.layerId)
                }
                markersDirty = true
            }
        }

        // Field-level patches (preserving private/hidden/unknown fields)
        for (patch in req.unitPatches) {
            val uid = patch.str("id")?.trim()?.takeIf { BoardIdentifiers.isSafeEntityId(it) }
                ?: return MapEditSaveOutcome.Rejected("单位补丁缺少合法 id。")
            val idx = markers.indexOfFirst { it.str("id") == uid }
            if (idx < 0) {
                if (req.forceOverwrite) continue
                return MapEditSaveOutcome.Conflict("单位 \"$uid\" 已被删除。")
            }
            val merged = markers[idx].toMutableMap()
            for ((k, v) in patch) {
                if (k == "id") continue
                if (v is JsonNull) merged.remove(k) else merged[k] = v
            }
            val targetLid = merged["layer"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: firstLayerId ?: req.layerId
            val targetLayer = layersById[targetLid]
                ?: return MapEditSaveOutcome.Rejected("单位 \"$uid\" 的目标图层 \"$targetLid\" 不存在。")
            val normalized = normalizeMarkerForLayer(JsonObject(merged), uid, targetLid, parseGrid(targetLayer), availableIcons)
                ?: return MapEditSaveOutcome.Rejected("单位 \"$uid\" 的坐标或样式无效。")
            if (normalized.second != null) return MapEditSaveOutcome.Rejected(normalized.second!!)
            markers[idx] = normalized.first
            markersDirty = true
        }

        // Non-colliding ID allocation for unitCreates against TRUE unfiltered markers
        val usedIds = markers.mapNotNullTo(mutableSetOf()) { it.str("id") }
        val createdIds = linkedMapOf<String, String>()
        for ((idx, rawCreate) in req.unitCreates.withIndex()) {
            val requestedId = rawCreate.str("id")?.trim()?.takeIf { BoardIdentifiers.isSafeEntityId(it) }
            val tempKey = rawCreate.str("tempId") ?: requestedId ?: "new_$idx"
            val finalId = allocateNonCollidingId(requestedId ?: "u", usedIds)
            usedIds += finalId
            createdIds[tempKey] = finalId
            val cleaned = rawCreate.toMutableMap()
            cleaned.remove("tempId")
            cleaned["id"] = JsonPrimitive(finalId)
            val targetLid = rawCreate.str("layer") ?: req.layerId
            val targetLayer = layersById[targetLid]
                ?: return MapEditSaveOutcome.Rejected("新建单位 \"$finalId\" 的目标图层 \"$targetLid\" 不存在。")
            val normalized = normalizeMarkerForLayer(JsonObject(cleaned), finalId, targetLid, parseGrid(targetLayer), availableIcons)
                ?: return MapEditSaveOutcome.Rejected("新建单位 \"$finalId\" 的坐标或样式无效。")
            if (normalized.second != null) return MapEditSaveOutcome.Rejected(normalized.second!!)
            markers += normalized.first
            markersDirty = true
        }

        // Removes: cascade ONLY paths incident to actually removed units
        val actuallyRemoved = linkedSetOf<String>()
        for (rid in req.unitRemoves) {
            if (markers.removeAll { it.str("id") == rid }) {
                actuallyRemoved += rid
                markersDirty = true
            }
        }
        var needsGridSnap = false
        val filteredPaths = if (actuallyRemoved.isEmpty() && conversionGrid == null) curPaths else {
            val onLayer = curMarkers.filter { (it.str("layer") ?: firstLayerId) == req.layerId }
                .mapNotNullTo(hashSetOf()) { it.str("id") }
            curPaths.mapNotNull { raw ->
                val path = raw as? JsonObject ?: return@mapNotNull raw
                val from = path.str("from")
                if (from in actuallyRemoved || path.str("to") in actuallyRemoved) return@mapNotNull null
                val via = path["via"] as? JsonArray
                if (conversionGrid == null || from !in onLayer || via.isNullOrEmpty()) return@mapNotNull path
                if (via.size > MAX_VECTOR_POINTS) return MapEditSaveOutcome.Rejected("路线折点超过 $MAX_VECTOR_POINTS 个上限。")
                val converted = via.map { point ->
                    convertEditorWaypoint(point, conversionGrid, oldGrid, nextGrid, worldScale) { needsGridSnap = true }
                        ?: return MapEditSaveOutcome.Rejected("无法原样保留路线折点位置，请调整地图尺寸或网格设置。")
                }
                JsonObject(path + ("via" to JsonArray(converted)))
            }
        }
        // A path omitted from the player projection can require rounding. Ask without returning its identity or coordinates.
        if (needsGridSnap && (req.conversionGrid?.get("snapWaypoints") as? JsonPrimitive)?.booleanOrNull != true) {
            return MapEditSaveOutcome.ConfirmGridSnap
        }
        val pathsDirty = filteredPaths != curPaths

        // Enforce unit count & byte limits
        if (markersDirty) {
            val byLayer = markers.groupingBy { it.str("layer") ?: firstLayerId }.eachCount()
            byLayer.entries.firstOrNull { it.value > MAX_UNITS_PER_LAYER }?.let {
                return MapEditSaveOutcome.Rejected("图层 \"${it.key}\" 的单位超过 $MAX_UNITS_PER_LAYER 个上限。")
            }
            val unitsBytes = JsonInstant.encodeToString(JsonArray.serializer(), JsonArray(markers)).toByteArray().size
            if (unitsBytes > MAX_UNITS_BYTES) {
                return MapEditSaveOutcome.Rejected("单位数据会达到 ${unitsBytes / 1024} KB，超过 ${MAX_UNITS_BYTES / 1024} KB 上限。")
            }
        }

        val stateUpdates = mutableListOf<Pair<List<String>, JsonElement>>()
        if (markersDirty) stateUpdates += markersPath to JsonArray(markers)
        if (pathsDirty) stateUpdates += pathsPath to JsonArray(filteredPaths)

        val liveIds = markers.mapNotNullTo(hashSetOf()) { it.str("id") }
        if (req.currentChanged) {
            val wanted = req.current?.trim()?.takeIf { it.isNotEmpty() }
            if (wanted == null) {
                stateUpdates += currentPath to JsonNull
            } else {
                val resolved = createdIds[wanted] ?: wanted
                if (resolved !in liveIds) return MapEditSaveOutcome.Rejected("焦点单位 \"$resolved\" 不存在。")
                stateUpdates += currentPath to JsonPrimitive(resolved)
            }
        } else if (curCurrent != null && curCurrent in actuallyRemoved) {
            stateUpdates += currentPath to JsonNull
        }

        val ops = mutableListOf<BoardOp>()
        if (panelOp != null) ops += panelOp
        if (stateUpdates.isNotEmpty()) {
            val statePatch = try {
                patchAtPaths(currentSnapshot.state, stateUpdates)
            } catch (e: BoardOpException) {
                return MapEditSaveOutcome.Rejected(e.message ?: "状态路径写入失败。")
            }
            ops += BoardOp.StateMerge(statePatch)
        }
        if (ops.isEmpty()) return MapEditSaveOutcome.Applied(emptyList(), createdIds)

        // Dry-run against currentSnapshot to enforce STATE_BYTES and BOARD_BYTES
        try {
            currentSnapshot.apply(ops) { hash -> currentBlobs.getValue(hash) }
        } catch (e: BoardOpException) {
            return MapEditSaveOutcome.Rejected(e.message ?: "超出看板大小限制。")
        }
        return MapEditSaveOutcome.Applied(ops, createdIds)
    }

    private fun validateAndNormalizeEditorLayer(
        layer: JsonObject,
        previousLayer: JsonObject,
        availableAssets: Set<String>,
        repackGridFog: Boolean,
    ): Pair<JsonObject, String?>? {
        val gridObj = (layer["grid"] as? JsonObject) ?: JsonObject(emptyMap())
        val rawType = gridObj.str("type")
        if (rawType != null && rawType !in setOf("square", "hex", "free")) {
            return layer to "grid.type 只能是 square、hex 或 free。"
        }
        val grid = parseGrid(layer)
        layer.str("bgImage")?.takeIf { it.isNotBlank() }?.let { bg ->
            if (BoardIdentifiers.isWebImage(bg)) return@let
            if (!bg.startsWith("asset:")) return layer to "bgImage 需为 asset:<名称> 或 HTTP(S) 图片地址。"
            val name = bg.removePrefix("asset:")
            if (!BoardIdentifiers.isSafeAssetId(name)) return layer to "bgImage 名称无效。"
            if (bg != previousLayer.str("bgImage") && name !in availableAssets) {
                return layer to "底图 \"$bg\" 不在这块看板的图片里。"
            }
        }
        layer.str("parent")?.takeIf { it.isNotBlank() }?.let { p ->
            if (!BoardIdentifiers.isSafeAssetId(p)) return layer to "parent \"$p\" 无效。"
        }

        if (!grid.free) {
            (layer["rules"] as? JsonArray)?.let { rules ->
                if (rules.size > MAX_RULES) return layer to "rules 超过 $MAX_RULES 条上限。"
                for ((i, el) in rules.withIndex()) {
                    val r = el as? JsonObject ?: return layer to "rules[$i] 必须是对象。"
                    if (r.str("op") !in RULE_OPS) return layer to "rules[$i] 的 op 无效。"
                    validateTerrainStyle(r, "rules[$i]")?.let { return layer to it }
                }
            }
            (layer["cells"] as? JsonObject)?.let { cells ->
                if (cells.size > MAX_CELL_ENTRIES) return layer to "单格覆写超过 $MAX_CELL_ENTRIES 个上限。"
                for ((k, v) in cells) {
                    val parsedCell = parseCellKey(k)
                    if (parsedCell == null || !grid.inBounds(parsedCell)) {
                        return layer to "cells 的键 \"$k\" 无效或超出网格范围。"
                    }
                    if (v is JsonNull) continue
                    val o = v as? JsonObject ?: return layer to "cells[\"$k\"] 必须是对象或 null。"
                    validateTerrainStyle(o, "cells[\"$k\"]")?.let { return layer to it }
                }
            }
            (layer["edges"] as? JsonObject)?.let { edges ->
                if (edges.size > MAX_EDGE_ENTRIES) return layer to "单边覆写超过 $MAX_EDGE_ENTRIES 条上限。"
                for ((k, v) in edges) {
                    if (normalizeEdgeKey(grid, k) == null) return layer to "edges 的键 \"$k\" 无效或不在网格内。"
                    if (v is JsonNull) continue
                    val o = v as? JsonObject ?: return layer to "edges[\"$k\"] 必须是对象或 null。"
                    validateTerrainStyle(o, "edges[\"$k\"]")?.let { return layer to it }
                }
            }
        } else {
            (layer["vectors"] as? JsonArray)?.let { vecs ->
                validateVectors(vecs)?.let { return layer to it }
            }
        }

        (layer["zones"] as? JsonArray)?.let { zones ->
            if (zones.size > MAX_ZONES) return layer to "区域超过 $MAX_ZONES 个上限。"
            for ((i, el) in zones.withIndex()) {
                val z = el as? JsonObject ?: return layer to "zones[$i] 必须是对象。"
                val zid = z.str("id")
                if (zid.isNullOrBlank() || !BoardIdentifiers.isSafeAssetId(zid)) return layer to "zones[$i] 的 id 无效。"
                validateTerrainStyle(z, "zones[$i]")?.let { return layer to it }
            }
        }

        val fogEl = layer["fog"]
        if (fogEl != null && fogEl !is JsonNull && fogEl !is JsonObject) {
            return layer to "fog 必须是对象。"
        }
        val fogObj = fogEl as? JsonObject
        validateFog(grid, fogObj)?.let { return layer to it }

        val out = layer.toMutableMap()
        if (grid.free) {
            out["worldBounds"] = JsonObject(
                mapOf(
                    "width" to JsonPrimitive(round(grid.worldWidth * 100.0) / 100.0),
                    "height" to JsonPrimitive(round(grid.worldHeight * 100.0) / 100.0),
                ),
            )
            out["grid"] = JsonObject(gridObj + ("type" to JsonPrimitive("free")))
        } else {
            out["cols"] = JsonPrimitive(grid.cols)
            out["rows"] = JsonPrimitive(grid.rows)
            out["grid"] = JsonObject(gridObj + ("type" to JsonPrimitive(if (grid.hex) "hex" else "square")))
            if (repackGridFog && fogObj != null && isFogEnabled(layer)) {
                val compiledFog = CompiledGridFog.compile(fogObj)
                val exceptions = linkedSetOf<Cell>()
                for (r in 0 until grid.rows) {
                    for (c in 0 until grid.cols) {
                        val cell = Cell(c, r)
                        if (compiledFog.isException(cell)) exceptions += cell
                    }
                }
                out["fog"] = packGridFog(grid, exceptions, defaultHidden = compiledFog.defaultHidden, enabled = true)
            }
        }
        return JsonObject(out) to null
    }

    private fun validateTerrainStyle(style: JsonObject, where: String): String? {
        style.str("fill")?.let {
            if (it !in FILL_TOKENS && !BoardSafeCss.isValidValue(it)) return "$where 的 fill \"$it\" 无效。"
        }
        style.str("color")?.let {
            if (!BoardSafeCss.isValidValue(it)) return "$where 的 color 未通过安全 CSS 检查。"
        }
        style.str("pattern")?.let {
            if (it !in PATTERNS) return "$where 的 pattern \"$it\" 无效。"
        }
        style.str("preset")?.let {
            if (it !in EDGE_PRESETS) return "$where 的 preset \"$it\" 无效。"
        }
        style.str("passable")?.let {
            if (Passable.of(it) == null) return "$where 的 passable \"$it\" 无效。"
        }
        return null
    }

    // Match the editor's Math.round at half-cent coordinates.
    private fun editorCoordinate(value: Double): Double = floor(value * 100 + 0.5) / 100

    private fun convertEditorWaypoint(
        point: JsonElement,
        grid: Grid,
        source: Grid,
        target: Grid,
        scale: Double,
        onSnap: () -> Unit,
    ): JsonArray? {
        val (x, y) = parsePoint(point) ?: return null
        val (left, top) = grid.pad
        val cell = if (target.free) {
            if (x % 1.0 != 0.0 || y % 1.0 != 0.0) return null
            Cell(x.toInt(), y.toInt())
        } else {
            if (!source.inWorld(x, y)) return null
            grid.clamp(pointToCell(grid, x / scale + left, y / scale + top))
        }
        if (!grid.inBounds(cell)) return null
        val (cx, cy) = cellCenter(grid, cell)
        val wx = editorCoordinate((cx - left) * scale)
        val wy = editorCoordinate((cy - top) * scale)
        if (target.free) {
            if (!target.inWorld(wx, wy)) return null
            return JsonArray(listOf(JsonPrimitive(wx), JsonPrimitive(wy)))
        }
        if (!target.inBounds(cell)) return null
        if (editorCoordinate(x) != wx || editorCoordinate(y) != wy) onSnap()
        return JsonArray(listOf(JsonPrimitive(cell.c), JsonPrimitive(cell.r)))
    }

    private fun convertEditorMarker(
        marker: JsonObject,
        source: Grid,
        target: Grid,
        grid: Grid,
        scale: Double,
        layerId: String,
    ): JsonObject? {
        val (left, top) = grid.pad
        val next = marker.toMutableMap()
        next["layer"] = JsonPrimitive(layerId)
        if (target.free) {
            val (cx, cy) = markerWorldPoint(grid, marker) ?: return null
            val x = editorCoordinate((cx - left) * scale)
            val y = editorCoordinate((cy - top) * scale)
            if (!target.inWorld(x, y)) return null
            next["x"] = JsonPrimitive(x)
            next["y"] = JsonPrimitive(y)
            next.remove("col")
            next.remove("row")
            next.remove("offsetX")
            next.remove("offsetY")
            return JsonObject(next)
        }
        val (x, y) = markerWorldPoint(source, marker) ?: return null
        if (!source.inWorld(x, y)) return null
        val cell = grid.clamp(pointToCell(grid, x / scale + left, y / scale + top))
        if (!target.inBounds(cell)) return null
        val (cx, cy) = cellCenter(grid, cell)
        val ox = (x / scale + left - cx) / (if (grid.hex) grid.cellSize + grid.gap else grid.cellSize)
        val oy = (y / scale + top - cy) / (if (grid.hex) grid.cellSize + grid.gap else grid.cellHeight)
        next["col"] = JsonPrimitive(cell.c)
        next["row"] = JsonPrimitive(cell.r)
        next.remove("x")
        next.remove("y")
        val snap = abs(ox) > 0.45 || abs(oy) > 0.45
        if (!snap && editorCoordinate((cx - left) * scale) != editorCoordinate(x)) next["offsetX"] = JsonPrimitive(ox) else next.remove("offsetX")
        if (!snap && editorCoordinate((cy - top) * scale) != editorCoordinate(y)) next["offsetY"] = JsonPrimitive(oy) else next.remove("offsetY")
        return JsonObject(next)
    }

    /** Converts a marker cleanly across `square ↔ hex ↔ free` transitions (Ruling 10-12). */
    fun convertMarkerCoordinates(
        marker: JsonObject,
        oldGrid: Grid,
        newGrid: Grid,
        layerId: String,
    ): JsonObject {
        val next = marker.toMutableMap()
        next["layer"] = JsonPrimitive(layerId)
        when {
            !oldGrid.free && newGrid.free -> {
                val (px, py) = markerWorldPoint(oldGrid, marker) ?: cellCenter(oldGrid, Cell(0, 0))
                val (wx, wy) = newGrid.clampWorld(px - oldGrid.pad[0], py - oldGrid.pad[1])
                next["x"] = JsonPrimitive(round(wx * 100.0) / 100.0)
                next["y"] = JsonPrimitive(round(wy * 100.0) / 100.0)
                next.remove("col")
                next.remove("row")
                next.remove("offsetX")
                next.remove("offsetY")
            }
            oldGrid.free && !newGrid.free -> {
                val (wx, wy) = markerWorldPoint(oldGrid, marker) ?: (0.0 to 0.0)
                val cell = newGrid.clamp(pointToCell(newGrid, wx + newGrid.pad[0], wy + newGrid.pad[1]))
                next["col"] = JsonPrimitive(cell.c)
                next["row"] = JsonPrimitive(cell.r)
                next.remove("x")
                next.remove("y")
            }
            newGrid.free -> {
                val (wx, wy) = markerWorldPoint(oldGrid, marker)?.let { newGrid.clampWorld(it.first, it.second) }
                    ?: (0.0 to 0.0)
                next["x"] = JsonPrimitive(round(wx * 100.0) / 100.0)
                next["y"] = JsonPrimitive(round(wy * 100.0) / 100.0)
                next.remove("col")
                next.remove("row")
                next.remove("offsetX")
                next.remove("offsetY")
            }
            else -> {
                val cell = markerCell(marker)?.let(newGrid::clamp) ?: Cell(0, 0)
                next["col"] = JsonPrimitive(cell.c)
                next["row"] = JsonPrimitive(cell.r)
                next.remove("x")
                next.remove("y")
            }
        }
        return JsonObject(next)
    }

    private fun normalizeMarkerForLayer(
        raw: JsonObject,
        uid: String,
        layerId: String,
        grid: Grid,
        availableIcons: Map<String, Set<String>>,
    ): Pair<JsonObject, String?>? {
        val next = raw.toMutableMap()
        next["id"] = JsonPrimitive(uid)
        next["layer"] = JsonPrimitive(layerId)
        raw.str("color")?.takeIf { it.isNotBlank() }?.let { color ->
            if (!BoardSafeCss.isValidValue(color)) return raw to "单位 \"$uid\" 的 color 未通过安全 CSS 检查。"
        }
        raw["childMap"]?.let { cm ->
            try {
                validateChildMap(cm, "单位 \"$uid\"")
            } catch (e: BoardOpException) {
                return raw to (e.message ?: "childMap 无效。")
            }
            if (cm is JsonNull) next.remove("childMap")
        }
        raw.str("icon")?.takeIf { it.isNotBlank() }?.let { iconRef ->
            if (availableIcons.isNotEmpty()) {
                val (resolved, found) = BoardIconPackValidator.resolveRef(iconRef, availableIcons)
                if (found) next["icon"] = JsonPrimitive(resolved)
            }
        }
        if (grid.free) {
            val pt = markerWorldPoint(grid, raw) ?: return raw to "自由画布单位 \"$uid\" 缺少合法的世界坐标 (x, y)。"
            val (wx, wy) = grid.clampWorld(pt.first, pt.second)
            next["x"] = JsonPrimitive(round(wx * 100.0) / 100.0)
            next["y"] = JsonPrimitive(round(wy * 100.0) / 100.0)
            next.remove("col")
            next.remove("row")
            next.remove("offsetX")
            next.remove("offsetY")
        } else {
            val cell = markerCell(raw)?.let(grid::clamp) ?: return raw to "网格单位 \"$uid\" 缺少合法的 (col, row)。"
            next["col"] = JsonPrimitive(cell.c)
            next["row"] = JsonPrimitive(cell.r)
            next.remove("x")
            next.remove("y")
            for (k in listOf("offsetX", "offsetY")) {
                next[k]?.let { v ->
                    (v as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.takeIf { it.isFinite() }?.let {
                        next[k] = JsonPrimitive(it.coerceIn(-0.45, 0.45))
                    }
                }
            }
        }
        return JsonObject(next) to null
    }

    private fun allocateNonCollidingId(base: String, used: Set<String>): String {
        val clean = base.ifBlank { "u" }.take(56)
        if (clean !in used && BoardIdentifiers.isSafeEntityId(clean)) return clean
        var n = 1
        while (true) {
            val cand = "${clean.take(54)}_$n"
            if (cand !in used && BoardIdentifiers.isSafeEntityId(cand)) return cand
            n++
        }
    }

    // ---------- small JSON helpers ----------

    fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    fun JsonObject.num(key: String): Double? = (this[key] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }?.takeIf { it.isFinite() }
    fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
}
