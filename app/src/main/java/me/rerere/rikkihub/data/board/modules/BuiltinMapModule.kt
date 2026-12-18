package me.rerere.rikkihub.data.board.modules

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.board.BoardAgentTools
import me.rerere.rikkihub.data.board.BoardDiagnostic
import me.rerere.rikkihub.data.board.BoardDraftContext
import me.rerere.rikkihub.data.board.BoardExtensionModule
import me.rerere.rikkihub.data.board.BoardIconPackValidator
import me.rerere.rikkihub.data.board.BoardIdentifiers
import me.rerere.rikkihub.data.board.BoardLimits
import me.rerere.rikkihub.data.board.BoardMap
import me.rerere.rikkihub.data.board.BoardMap.Cell
import me.rerere.rikkihub.data.board.BoardMap.num
import me.rerere.rikkihub.data.board.BoardMap.str
import me.rerere.rikkihub.data.board.BoardOp
import me.rerere.rikkihub.data.board.BoardOpException
import me.rerere.rikkihub.data.board.BoardPanelType
import me.rerere.rikkihub.data.board.BoardSafeCss
import me.rerere.rikkihub.data.board.BoardSnapshot
import me.rerere.rikkihub.data.board.BoardValidationContext
import me.rerere.rikkihub.data.board.TransactOutcome
import me.rerere.rikkihub.data.board.TransactPlan
import me.rerere.rikkihub.utils.JsonInstant
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.roundToInt

/**
 * Version 2 maps (`{"type":"map","version":2}`): square / hex grid maps and free vector canvases.
 * Agent tools edit terrain/fog (panel content) and units (`state._map_units.<panelId>` unless bound elsewhere),
 * plus validation diagnostics. `map` itself stays a core declarative type, so [componentTypes] is empty.
 */
object BuiltinMapModule : BoardExtensionModule {
    override val id: String = "map"
    override val componentTypes: Set<String> = emptySet()

    const val CANVAS = "board_map_canvas"
    const val UNITS = "board_map_units"
    const val QUERY = "board_map_query"

    private val COMPASS_8 = arrayOf("北", "东北", "东", "东南", "南", "西南", "西", "西北")

    override fun tools(draft: BoardDraftContext): List<Tool> = listOf(canvasTool(draft), unitsTool(draft), queryTool(draft))

    override fun validateNode(node: JsonObject, ctx: BoardValidationContext): List<BoardDiagnostic> {
        if (!BoardMap.isV2(node)) return emptyList()
        val out = mutableListOf<BoardDiagnostic>()
        fun warn(code: String, msg: String) {
            out += BoardDiagnostic(BoardDiagnostic.Severity.WARNING, code, msg)
        }
        val layers = BoardMap.layers(node)
        if (layers.isEmpty()) warn("MAP_NO_LAYER", "地图没有任何图层，需要至少一个 layers 项。")
        if (layers.size > BoardMap.MAX_LAYERS) warn("MAP_LIMIT", "地图最多 ${BoardMap.MAX_LAYERS} 个图层，多出的不会显示。")
        val ids = mutableSetOf<String>()
        for (layer in layers.take(BoardMap.MAX_LAYERS)) {
            val layerId = layer.str("id").orEmpty()
            if (layerId.isBlank() || !ids.add(layerId)) warn("MAP_LAYER_ID", "图层 id \"$layerId\" 为空或重复。")
            val grid = BoardMap.parseGrid(layer)
            if (!grid.free) {
                val rawCols = layer.num("cols")?.toInt()
                val rawRows = layer.num("rows")?.toInt()
                if ((rawCols != null && rawCols != grid.cols) || (rawRows != null && rawRows != grid.rows)) {
                    warn("MAP_LIMIT", "图层 \"$layerId\" 的 ${rawCols}×$rawRows 超出范围（每边 ${BoardMap.MIN_SIDE}–${BoardMap.MAX_SIDE}，总格数不超过 ${BoardMap.MAX_GRID_CELLS}），按 ${grid.cols}×${grid.rows} 显示。")
                }
                val raster = BoardMap.rasterize(grid, layer)
                raster.diagnostics.take(8).forEach { warn("MAP_TERRAIN", "图层 \"$layerId\"：$it") }
                for ((cell, style) in raster.cells) {
                    val fill = style.str("fill") ?: continue
                    if (fill !in BoardMap.FILL_TOKENS && !BoardSafeCss.isValidValue(fill)) {
                        warn("MAP_TERRAIN", "图层 \"$layerId\" 格 [${cell.c},${cell.r}] 的填色 \"$fill\" 无效。")
                        break
                    }
                }
            } else {
                (layer["vectors"] as? JsonArray)?.let { vecs ->
                    BoardMap.validateVectors(vecs)?.let { warn("MAP_TERRAIN", "图层 \"$layerId\"：$it") }
                }
            }
            (layer["fog"] as? JsonObject)?.let { fog ->
                BoardMap.validateFog(grid, fog)?.let { warn("MAP_FOG", "图层 \"$layerId\"：$it") }
            }
            layer.str("bgImage")?.takeIf { it.isNotBlank() }?.let { bg ->
                if (BoardIdentifiers.isWebImage(bg)) return@let
                if (!bg.startsWith("asset:")) warn("MAP_BG", "图层 \"$layerId\" 的 bgImage 需为 asset:<名称> 或 HTTP(S) 图片地址。")
                else if (bg.removePrefix("asset:") !in ctx.availableAssets) warn("MISSING_ASSET", "图层 \"$layerId\" 的底图 \"$bg\" 不在这块看板的图片里。")
            }
        }
        return out
    }

    // ---------- locating the map ----------

    private class MapRef(
        val panelId: String,
        val title: String,
        val tree: JsonElement,
        val nodePath: String,
        val node: JsonObject,
    ) {
        val layers: List<JsonObject> get() = BoardMap.layers(node)

        private fun bind(key: String, default: String): List<String> = BoardMap.bindPath(node, panelId, key, default)

        val markersPath get() = bind("markersBind", "markers")
        val pathsPath get() = bind("pathsBind", "paths")
        val layerPath get() = bind("layerBind", "layer")
        val currentPath get() = bind("currentBind", "current")

        fun layer(id: String?): JsonObject? = layers.firstOrNull { it.str("id") == id }

        fun activeLayerId(state: JsonObject): String? = BoardMap.activeLayer(node, panelId, state)?.str("id")

        /** The panel body with the targeted map node replaced by [next]. */
        fun contentWith(next: JsonObject): String =
            JsonInstant.encodeToString(JsonElement.serializer(), BoardMap.replaceV2MapAt(tree, nodePath, next) ?: next)
    }

    private fun loadMap(snapshot: BoardSnapshot, readBlob: (String) -> String?, panelId: String): MapRef {
        val panel = snapshot.panels.firstOrNull { it.id == panelId }
            ?: throw BoardOpException("没有编号为 \"$panelId\" 的面板。可以先用 $CANVAS(action=\"init\") 建一张地图。")
        if (panel.type != BoardPanelType.COMPONENT) throw BoardOpException("面板 \"$panelId\" 不是组件面板，里面没有网格地图。")
        val tree = readBlob(panel.contentHash)?.let { runCatching { JsonInstant.parseToJsonElement(it) }.getOrNull() }
            ?: throw BoardOpException("面板 \"$panelId\" 的内容无法解析。")
        val located = BoardMap.walkV2Maps(tree, prefix = "r").firstOrNull()
            ?: throw BoardOpException("面板 \"$panelId\" 里没有网格地图（version 2 的 map）。旧版百分比地图请用 board_apply 修改。")
        return MapRef(panelId, panel.title, tree, located.nodePath, located.node)
    }

    private fun markers(map: MapRef, state: JsonObject): List<JsonObject> =
        (BoardMap.readPath(state, map.markersPath) as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

    private fun paths(map: MapRef, state: JsonObject): List<JsonObject> =
        (BoardMap.readPath(state, map.pathsPath) as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

    private fun JsonObject.id(): String? = str("id")

    private fun reply(outcome: TransactOutcome<String>): List<UIMessagePart> = listOf(
        UIMessagePart.Text(
            when (outcome) {
                is TransactOutcome.Rejected -> "未应用：${outcome.reason}"
                is TransactOutcome.Committed -> BoardAgentTools.formatDiagnostics(outcome.value, outcome.diagnostics)
            },
        ),
    )

    private fun info(code: String, msg: String) = BoardDiagnostic(BoardDiagnostic.Severity.INFO, code, msg)
    private fun warning(code: String, msg: String) = BoardDiagnostic(BoardDiagnostic.Severity.WARNING, code, msg)

    private fun JsonObject.panelIdArg(): String =
        str("panelId")?.trim()?.takeIf { BoardIdentifiers.isSafeAssetId(it) }
            ?: throw BoardOpException("panelId 缺失或无效。")

    // ---------- board_map_canvas ----------

    private fun canvasTool(draft: BoardDraftContext) = Tool(
        name = CANVAS,
        description = "建立地图（方格、六边形或自由矢量画布）并修改地形、迷雾、网格尺寸和图层。单位的位置用 $UNITS 改。",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    putJsonObject("action") {
                        put("type", "string")
                        put("description", "init 新建或整张替换地图；paint 改一个图层的地形或自由矢量图元；fog 开关/揭开/遮盖战争迷雾（地形锁定时仍可用）；grid 改行列数、画布尺寸和形态；layer_add / layer_remove 增删图层；layer_switch 切换显示的图层")
                    }
                    putJsonObject("panelId") { put("type", "string"); put("description", "地图面板编号") }
                    putJsonObject("title") { put("type", "string"); put("description", "init 时的面板标题") }
                    putJsonObject("layers") {
                        put("type", "array")
                        putJsonObject("items") { put("type", "object") }
                        put("description", "init 用：[{id, label, parent?, cols, rows, worldBounds?:{width,height}, grid:{type:\"square\"|\"hex\"|\"free\", cellSize, cellGap, hexOrientation:\"pointy\"|\"flat\", visible, snap, snapSubdiv, coordLabels}, scale:{perCell, unit}}]")
                    }
                    putJsonObject("layer") { put("type", "object"); put("description", "layer_add 用：一个图层对象，写法同 layers 的一项") }
                    putJsonObject("layerId") { put("type", "string"); put("description", "要操作的图层；不写就用当前显示的图层") }
                    putJsonObject("rules") {
                        put("type", "array")
                        putJsonObject("items") { put("type", "object") }
                        put("description", "网格图层 paint 用，按顺序绘制：rect_fill、cells_fill、cells_clear、rect_border、region_border、edge_line（仅方格）、edge_clear_rect")
                    }
                    putJsonObject("replaceRules") { put("type", "boolean"); put("description", "paint 时先清空原有 rules 再写入") }
                    putJsonObject("cells") {
                        put("type", "array")
                        putJsonObject("items") { put("type", "object") }
                        put("description", "网格图层 paint 用，单格覆写：[{at:[列,行], fill, pattern, tag, passable}]；clear:true 去掉覆写，erase:true 写入 null 擦除规则填色")
                    }
                    putJsonObject("edges") {
                        put("type", "array")
                        putJsonObject("items") { put("type", "object") }
                        put("description", "网格图层 paint 用，单边覆写：between 或 cell_edge；clear:true 去掉覆写，erase:true 写入 null 擦除规则墙体")
                    }
                    putJsonObject("vectors") {
                        put("type", "array")
                        putJsonObject("items") { put("type", "object") }
                        put("description", "自由画布（grid.type=\"free\"）paint 用，按 id 新增或修改矢量图元：{id, kind:\"polygon\"|\"polyline\"|\"bezier\"|\"ellipse\"|\"rect\", points/center/rx/ry/x/y/width/height, fill, stroke, strokeWidth, pattern, borderPreset, passable, closed, label, zIndex}；delete:true 删除")
                    }
                    putJsonObject("replaceVectors") { put("type", "boolean"); put("description", "自由画布 paint 时先清空原有 vectors 再写入") }
                    putJsonObject("zones") {
                        put("type", "array")
                        putJsonObject("items") { put("type", "object") }
                        put("description", "paint 用，按 id 新增或修改区域：网格用 from/to|cells|disk，自由画布用 polygon|rect|circle；delete:true 删除")
                    }
                    putJsonObject("enabled") { put("type", "boolean"); put("description", "fog 用：是否开启战争迷雾") }
                    putJsonObject("defaultHidden") { put("type", "boolean"); put("description", "fog 用：默认隐藏（true）还是默认可见（false）") }
                    putJsonObject("reset") { put("type", "boolean"); put("description", "fog 用：先重置为默认状态再应用 reveal/cover") }
                    putJsonObject("reveal") { put("description", "fog 用：揭开区域（对象或数组）。网格支持 from/to、cells、disk、zone、all；自由画布支持 circle/rect/polygon、zone、all") }
                    putJsonObject("cover") { put("description", "fog 用：重新遮盖区域，写法同 reveal") }
                    putJsonObject("cols") { put("type", "integer") }
                    putJsonObject("rows") { put("type", "integer") }
                    putJsonObject("worldBounds") { put("type", "object"); put("description", "grid 用：{width, height}，范围 120..2400") }
                    putJsonObject("parent") { put("type", "string"); put("description", "grid 用：上级图层 id（空字符串清除）") }
                    putJsonObject("grid") { put("type", "object"); put("description", "grid 用：要改的网格字段（含 type:\"square\"|\"hex\"|\"free\", snap, snapSubdiv）") }
                    putJsonObject("flags") { put("type", "object"); put("description", "init 用：pinned、collapsed、index") }
                },
                required = listOf("action", "panelId"),
            )
        },
        execute = { args ->
            val obj = args as? JsonObject ?: return@Tool listOf(UIMessagePart.Text("未应用：参数必须是对象。"))
            reply(
                draft.transact { snapshot, readBlob ->
                    val panelId = obj.panelIdArg()
                    when (val action = obj.str("action")) {
                        "init" -> initMap(snapshot, readBlob, panelId, obj)
                        "paint", "grid", "fog", "layer_add", "layer_remove" -> {
                            val map = loadMap(snapshot, readBlob, panelId)
                            when (action) {
                                "paint" -> paint(snapshot, map, obj)
                                "grid" -> regrid(snapshot, map, obj)
                                "fog" -> editFog(snapshot, map, obj)
                                "layer_add" -> addLayer(map, obj)
                                else -> removeLayer(snapshot, map, obj)
                            }
                        }
                        "layer_switch" -> {
                            val map = loadMap(snapshot, readBlob, panelId)
                            val layerId = obj.str("layerId")?.takeIf { map.layer(it) != null }
                                ?: throw BoardOpException("没有图层 \"${obj.str("layerId")}\"。现有图层：${map.layers.mapNotNull { it.id() }.joinToString("、")}")
                            TransactPlan(
                                listOf(BoardOp.StateMerge(BoardMap.patchAtPath(snapshot.state, map.layerPath, JsonPrimitive(layerId)))),
                                "已切换到图层 \"$layerId\"。",
                            )
                        }
                        else -> throw BoardOpException("action 只能是 init、paint、fog、grid、layer_add、layer_remove、layer_switch。")
                    }
                },
            )
        },
    )

    private fun normalizeLayer(raw: JsonObject, idx: Int): JsonObject {
        val id = raw.str("id")?.trim()?.takeIf { BoardIdentifiers.isSafeAssetId(it) }
            ?: throw BoardOpException("layers[$idx] 的 id 缺失或无效。")
        val gridObj = (raw["grid"] as? JsonObject) ?: JsonObject(emptyMap())
        val type = gridObj.str("type")
        if (type != null && type !in setOf("square", "hex", "free")) {
            throw BoardOpException("layers[$idx].grid.type 只能是 square、hex 或 free。")
        }
        raw.str("parent")?.takeIf { it.isNotBlank() }?.let { parent ->
            if (!BoardIdentifiers.isSafeAssetId(parent)) throw BoardOpException("layers[$idx].parent \"$parent\" 无效。")
        }
        val grid = BoardMap.parseGrid(raw)
        if (grid.free) {
            (raw["vectors"] as? JsonArray)?.let { vecs ->
                BoardMap.validateVectors(vecs)?.let { throw BoardOpException("layers[$idx]：$it") }
            }
        }
        (raw["fog"] as? JsonObject)?.let { fog ->
            BoardMap.validateFog(grid, fog)?.let { throw BoardOpException("layers[$idx]：$it") }
        }
        val next = raw.toMutableMap()
        next["id"] = JsonPrimitive(id)
        next["cols"] = JsonPrimitive(grid.cols)
        next["rows"] = JsonPrimitive(grid.rows)
        val typeWire = when {
            grid.free -> "free"
            grid.hex -> "hex"
            else -> "square"
        }
        next["grid"] = JsonObject(mapOf("type" to JsonPrimitive(typeWire)) + gridObj)
        if (grid.free) {
            next["worldBounds"] = JsonObject(
                mapOf(
                    "width" to JsonPrimitive(round2(grid.worldWidth)),
                    "height" to JsonPrimitive(round2(grid.worldHeight)),
                ),
            )
        }
        return JsonObject(next)
    }

    private fun initMap(snapshot: BoardSnapshot, readBlob: (String) -> String?, panelId: String, obj: JsonObject): TransactPlan<String> {
        val rawLayers = (obj["layers"] as? JsonArray)?.mapNotNull { it as? JsonObject }?.takeIf { it.isNotEmpty() }
            ?: throw BoardOpException("init 需要 layers，至少一个图层。")
        if (rawLayers.size > BoardMap.MAX_LAYERS) throw BoardOpException("最多 ${BoardMap.MAX_LAYERS} 个图层。")
        val layers = rawLayers.mapIndexed { i, l -> normalizeLayer(l, i) }
        if (layers.map { it.id() }.toSet().size != layers.size) throw BoardOpException("图层 id 不能重复。")
        val existing = snapshot.panels.firstOrNull { it.id == panelId }
        var previous: JsonObject? = null
        var previousTree: JsonElement? = null
        var previousPath: String? = null
        if (existing != null) {
            previousTree = readBlob(existing.contentHash)?.let { runCatching { JsonInstant.parseToJsonElement(it) }.getOrNull() }
            val loc = previousTree?.let { BoardMap.walkV2Maps(it, prefix = "r").firstOrNull() }
                ?: throw BoardOpException("面板 \"$panelId\" 已经存在，而且不是网格地图。换一个 panelId，或先删掉那个面板。")
            previous = loc.node
            previousPath = loc.nodePath
        }
        // Replacing keeps the node's other settings (binds, action, iconPack and fields of later versions).
        val node = JsonObject(
            (previous ?: JsonObject(mapOf("type" to JsonPrimitive("map"), "iconPack" to JsonPrimitive("core-map-v1")))) +
                mapOf("version" to JsonPrimitive(2), "layers" to JsonArray(layers)),
        )
        val outTree = if (previousTree != null && previousPath != null) {
            BoardMap.replaceV2MapAt(previousTree, previousPath, node) ?: node
        } else {
            node
        }
        val content = checkedContent(JsonInstant.encodeToString(JsonElement.serializer(), outTree))
        val flags = obj["flags"] as? JsonObject ?: JsonObject(emptyMap())
        val title = obj.str("title")?.takeIf { it.isNotBlank() }
        val op = if (existing != null) {
            BoardOp.PanelSet(
                id = panelId,
                title = title,
                content = content,
                pinned = (flags["pinned"] as? JsonPrimitive)?.booleanOrNull,
                collapsed = (flags["collapsed"] as? JsonPrimitive)?.booleanOrNull,
            )
        } else {
            BoardOp.PanelAdd(
                id = panelId,
                title = title ?: "地图",
                type = BoardPanelType.COMPONENT,
                content = content,
                dock = null,
                index = (flags["index"] as? JsonPrimitive)?.intOrNull,
                pinned = (flags["pinned"] as? JsonPrimitive)?.booleanOrNull ?: false,
                collapsed = (flags["collapsed"] as? JsonPrimitive)?.booleanOrNull ?: false,
                background = false,
                bare = false,
            )
        }
        val summary = layers.joinToString("；") { l ->
            val g = BoardMap.parseGrid(l)
            when {
                g.free -> "${l.id()} 自由画布 ${g.worldWidth.roundToInt()}×${g.worldHeight.roundToInt()}"
                g.hex -> "${l.id()} 六边形 ${g.cols}×${g.rows}"
                else -> "${l.id()} 方格 ${g.cols}×${g.rows}"
            }
        }
        return TransactPlan(listOf(op), "已${if (existing != null) "替换" else "新建"}地图 \"$panelId\"：$summary。")
    }

    private fun targetLayer(map: MapRef, state: JsonObject, obj: JsonObject): JsonObject {
        val id = obj.str("layerId") ?: map.activeLayerId(state)
        return map.layer(id) ?: throw BoardOpException("没有图层 \"$id\"。现有图层：${map.layers.mapNotNull { it.id() }.joinToString("、")}")
    }

    private fun withLayer(map: MapRef, layerId: String, next: JsonObject?): JsonObject {
        val layers = map.layers.mapNotNull { if (it.id() == layerId) next else it }
        return JsonObject(map.node + ("layers" to JsonArray(layers)))
    }

    private fun setContent(map: MapRef, node: JsonObject) = BoardOp.PanelSet(id = map.panelId, content = checkedContent(map.contentWith(node)))

    /** Rejects in Chinese before BoardLimits.PANEL_BYTES would reject in English. */
    private fun checkedContent(content: String): String {
        val bytes = content.toByteArray().size
        if (bytes > BoardLimits.PANEL_BYTES) {
            throw BoardOpException("地图面板会变成 ${bytes / 1024} KB，超过单个面板 ${BoardLimits.PANEL_BYTES / 1024} KB 的上限。请精简规则、图元或删掉用不到的图层。")
        }
        return content
    }

    private fun paint(snapshot: BoardSnapshot, map: MapRef, obj: JsonObject): TransactPlan<String> {
        val layer = targetLayer(map, snapshot.state, obj)
        val layerId = layer.id()!!
        val grid = BoardMap.parseGrid(layer)
        return if (grid.free) paintFree(map, layer, layerId, grid, obj) else paintGrid(map, layer, layerId, grid, obj)
    }

    private fun paintGrid(
        map: MapRef,
        layer: JsonObject,
        layerId: String,
        grid: BoardMap.Grid,
        obj: JsonObject,
    ): TransactPlan<String> {
        if (obj["vectors"] != null) {
            throw BoardOpException("当前图层 \"$layerId\" 是网格图层，不支持 vectors；请使用 rules/cells/edges，或先通过 action=\"grid\" 切为 free 自由画布。")
        }
        val diagnostics = mutableListOf<BoardDiagnostic>()
        val next = layer.toMutableMap()
        val changes = mutableListOf<String>()

        (obj["rules"] as? JsonArray)?.let { added ->
            val base = if ((obj["replaceRules"] as? JsonPrimitive)?.booleanOrNull == true) emptyList() else (layer["rules"] as? JsonArray).orEmpty()
            added.forEachIndexed { i, r ->
                val op = (r as? JsonObject)?.str("op")
                if (op !in BoardMap.RULE_OPS) throw BoardOpException("rules[$i] 的 op \"$op\" 无效，可用：${BoardMap.RULE_OPS.joinToString("、")}")
                checkStyle(r as JsonObject, "rules[$i]")
            }
            val merged = base + added
            if (merged.size > BoardMap.MAX_RULES) throw BoardOpException("一个图层最多 ${BoardMap.MAX_RULES} 条 rules，可以用 replaceRules 重写。")
            next["rules"] = JsonArray(merged)
            changes += "规则 ${added.size} 条"
        }
        obj["cells"]?.let { raw ->
            val patch = raw as? JsonArray ?: throw BoardOpException("cells 必须是数组：[{at:[列,行], fill, …}]。")
            val cells = ((layer["cells"] as? JsonObject) ?: JsonObject(emptyMap())).toMutableMap()
            patch.forEachIndexed { i, el ->
                val o = el as? JsonObject ?: throw BoardOpException("cells[$i] 必须是对象。")
                val cell = o["at"]?.let(BoardMap::parseCell)?.takeIf { grid.inBounds(it) }
                    ?: throw BoardOpException("cells[$i] 的 at 要写成 [列, 行]，并且在 ${grid.cols}×${grid.rows} 的网格内（列 0–${grid.cols - 1}，行 0–${grid.rows - 1}）。")
                when {
                    (o["clear"] as? JsonPrimitive)?.booleanOrNull == true -> cells.remove(cell.key)
                    (o["erase"] as? JsonPrimitive)?.booleanOrNull == true -> cells[cell.key] = JsonNull
                    else -> {
                        val style = JsonObject(o - setOf("at", "clear", "erase"))
                        checkStyle(style, "cells[$i]")
                        cells[cell.key] = style
                    }
                }
            }
            if (cells.size > BoardMap.MAX_CELL_ENTRIES) throw BoardOpException("单格覆写最多 ${BoardMap.MAX_CELL_ENTRIES} 个，大片区域请用 rules。")
            next["cells"] = JsonObject(cells)
            changes += "单格 ${patch.size} 个"
        }
        obj["edges"]?.let { raw ->
            val patch = raw as? JsonArray ?: throw BoardOpException("edges 必须是数组：[{between:[[列,行],[列,行]], preset}]。")
            val edges = ((layer["edges"] as? JsonObject) ?: JsonObject(emptyMap())).toMutableMap()
            val entries: List<Triple<String, Boolean, JsonElement>> = patch.mapIndexed { i, el ->
                val o = el as? JsonObject ?: throw BoardOpException("edges[$i] 必须是对象。")
                val key = BoardMap.resolveEdgeRef(grid, o)
                    ?: throw BoardOpException("edges[$i] 指的不是网格里的一条边：between 要写两个相邻格，cell_edge 要写网格内的格和它的一个方向。")
                val isClear = (o["clear"] as? JsonPrimitive)?.booleanOrNull == true
                val isErase = (o["erase"] as? JsonPrimitive)?.booleanOrNull == true
                when {
                    isClear -> Triple(key, true, JsonNull)
                    isErase -> Triple(key, false, JsonNull)
                    else -> Triple(key, false, JsonObject(o - setOf("between", "cell_edge", "key", "clear", "erase")))
                }
            }
            for ((key, isClear, value) in entries) {
                when {
                    isClear -> edges.remove(key)
                    value is JsonNull -> edges[key] = JsonNull
                    value is JsonObject -> {
                        checkStyle(value, "edges[\"$key\"]")
                        edges[key] = value
                    }
                }
            }
            if (edges.size > BoardMap.MAX_EDGE_ENTRIES) throw BoardOpException("单边覆写最多 ${BoardMap.MAX_EDGE_ENTRIES} 条，成片的墙请用 rules。")
            next["edges"] = JsonObject(edges)
            changes += "单边 ${entries.size} 条"
        }
        (obj["zones"] as? JsonArray)?.let { patch ->
            val zones = (layer["zones"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.toMutableList()
            patch.forEachIndexed { i, el ->
                val z = el as? JsonObject ?: throw BoardOpException("zones[$i] 必须是对象。")
                val zid = z.str("id")?.takeIf { BoardIdentifiers.isSafeAssetId(it) } ?: throw BoardOpException("zones[$i] 的 id 缺失或无效。")
                val at = zones.indexOfFirst { it.id() == zid }
                if ((z["delete"] as? JsonPrimitive)?.booleanOrNull == true) {
                    if (at >= 0) zones.removeAt(at)
                    return@forEachIndexed
                }
                val merged = if (at >= 0) JsonObject(zones[at] + z) else z
                if (BoardMap.select(grid, merged).isNullOrEmpty()) throw BoardOpException("区域 \"$zid\" 没有落在网格内的格子（用 from/to 或 cells）。")
                if (at >= 0) zones[at] = merged else zones += merged
            }
            if (zones.size > BoardMap.MAX_ZONES) throw BoardOpException("一个图层最多 ${BoardMap.MAX_ZONES} 个区域。")
            next["zones"] = JsonArray(zones)
            changes += "区域 ${patch.size} 个"
        }
        if (changes.isEmpty()) throw BoardOpException("paint 需要 rules、cells、edges 或 zones 中至少一项。")
        val nextLayer = JsonObject(next)
        BoardMap.rasterize(grid, nextLayer).diagnostics.forEach { diagnostics += warning("MAP_TERRAIN", it) }
        return TransactPlan(
            listOf(setContent(map, withLayer(map, layerId, nextLayer))),
            "已修改图层 \"$layerId\" 的地形（${changes.joinToString("，")}）。",
            diagnostics,
        )
    }

    private fun paintFree(
        map: MapRef,
        layer: JsonObject,
        layerId: String,
        grid: BoardMap.Grid,
        obj: JsonObject,
    ): TransactPlan<String> {
        if (obj["rules"] != null || obj["cells"] != null || obj["edges"] != null) {
            throw BoardOpException("当前图层 \"$layerId\" 是自由画布（free），请使用 vectors 和 zones 绘制，不要传 rules/cells/edges。")
        }
        val next = layer.toMutableMap()
        val changes = mutableListOf<String>()

        val replaceVectors = (obj["replaceVectors"] as? JsonPrimitive)?.booleanOrNull == true
        if (obj["vectors"] != null || replaceVectors) {
            val rawVecs = obj["vectors"]?.let {
                it as? JsonArray ?: throw BoardOpException("vectors 必须是数组。")
            } ?: JsonArray(emptyList())
            val list = if (replaceVectors) {
                mutableListOf()
            } else {
                (layer["vectors"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.toMutableList()
            }
            val existingIds = list.mapNotNullTo(mutableSetOf()) { it.id() }
            rawVecs.forEachIndexed { i, el ->
                val v = el as? JsonObject ?: throw BoardOpException("vectors[$i] 必须是对象。")
                val rawId = v.str("id")?.trim()
                if ((v["delete"] as? JsonPrimitive)?.booleanOrNull == true) {
                    if (rawId.isNullOrBlank()) throw BoardOpException("vectors[$i] 删除需要 id。")
                    list.removeAll { it.id() == rawId }
                    return@forEachIndexed
                }
                val vid = if (!rawId.isNullOrBlank()) {
                    if (!BoardIdentifiers.isSafeEntityId(rawId)) throw BoardOpException("vectors[$i].id \"$rawId\" 无效。")
                    rawId
                } else {
                    var n = list.size + 1
                    while ("v_$n" in existingIds) n++
                    "v_$n"
                }
                existingIds += vid
                val at = list.indexOfFirst { it.id() == vid }
                val baseMap = (if (at >= 0) list[at] else JsonObject(emptyMap())).toMutableMap()
                for ((k, value) in v) {
                    if (k == "delete") continue
                    if (value is JsonNull) baseMap.remove(k) else baseMap[k] = value
                }
                baseMap["id"] = JsonPrimitive(vid)
                // Canonicalize legacy `width` alias on bezier/polyline into `strokeWidth` when absent (10-13).
                val kind = (baseMap["kind"] as? JsonPrimitive)?.contentOrNull
                if ((kind == "bezier" || kind == "polyline") && "strokeWidth" !in baseMap && "width" in baseMap) {
                    baseMap["strokeWidth"] = baseMap["width"]!!
                }
                val merged = JsonObject(baseMap)
                if (at >= 0) list[at] = merged else list += merged
            }
            val arr = JsonArray(list)
            BoardMap.validateVectors(arr)?.let { throw BoardOpException(it) }
            next["vectors"] = arr
            changes += "矢量图元 ${rawVecs.size} 个"
        }

        (obj["zones"] as? JsonArray)?.let { patch ->
            val zones = (layer["zones"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.toMutableList()
            patch.forEachIndexed { i, el ->
                val z = el as? JsonObject ?: throw BoardOpException("zones[$i] 必须是对象。")
                val zid = z.str("id")?.takeIf { BoardIdentifiers.isSafeAssetId(it) }
                    ?: throw BoardOpException("zones[$i] 的 id 缺失或无效。")
                val at = zones.indexOfFirst { it.id() == zid }
                if ((z["delete"] as? JsonPrimitive)?.booleanOrNull == true) {
                    if (at >= 0) zones.removeAt(at)
                    return@forEachIndexed
                }
                val merged = if (at >= 0) JsonObject(zones[at] + (z - "delete")) else JsonObject(z - "delete")
                if (BoardMap.zoneInteriorPoint(merged, grid) == null) {
                    throw BoardOpException("自由画布区域 \"$zid\" 缺少合法几何（polygon、rect 或 circle）。")
                }
                if (at >= 0) zones[at] = merged else zones += merged
            }
            if (zones.size > BoardMap.MAX_ZONES) throw BoardOpException("一个图层最多 ${BoardMap.MAX_ZONES} 个区域。")
            next["zones"] = JsonArray(zones)
            changes += "区域 ${patch.size} 个"
        }

        if (changes.isEmpty()) throw BoardOpException("自由画布 paint 需要 vectors、replaceVectors 或 zones 中至少一项。")
        return TransactPlan(
            listOf(setContent(map, withLayer(map, layerId, JsonObject(next)))),
            "已修改自由画布图层 \"$layerId\"（${changes.joinToString("，")}）。",
        )
    }

    private fun editFog(snapshot: BoardSnapshot, map: MapRef, obj: JsonObject): TransactPlan<String> {
        val layer = targetLayer(map, snapshot.state, obj)
        val layerId = layer.id()!!
        val grid = BoardMap.parseGrid(layer)
        val curFog = layer["fog"] as? JsonObject
        val curEnabled = BoardMap.isFogEnabled(layer)
        val reset = (obj["reset"] as? JsonPrimitive)?.booleanOrNull == true
        val hasOps = obj["reveal"] != null || obj["cover"] != null
        val nextEnabled = (obj["enabled"] as? JsonPrimitive)?.booleanOrNull ?: if (hasOps || reset) true else curEnabled
        val nextDefaultHidden = (obj["defaultHidden"] as? JsonPrimitive)?.booleanOrNull
            ?: (curFog?.get("defaultHidden") as? JsonPrimitive)?.booleanOrNull
            ?: true

        fun toObjectList(el: JsonElement?, name: String): List<JsonObject> = when (el) {
            null, JsonNull -> emptyList()
            is JsonObject -> listOf(el)
            is JsonArray -> el.mapIndexed { i, item ->
                item as? JsonObject ?: throw BoardOpException("$name[$i] 必须是对象。")
            }
            else -> throw BoardOpException("$name 必须是对象或对象数组。")
        }

        val reveals = toObjectList(obj["reveal"], "reveal")
        val covers = toObjectList(obj["cover"], "cover")

        val nextFog: JsonObject = if (!grid.free) {
            val allCells = linkedSetOf<Cell>()
            for (r in 0 until grid.rows) for (c in 0 until grid.cols) allCells += Cell(c, r)
            val revealed = linkedSetOf<Cell>()
            if (reset || (!curEnabled && curFog == null)) {
                if (!nextDefaultHidden) revealed += allCells
            } else if (curFog != null && curEnabled) {
                for (cell in allCells) if (BoardMap.isCellRevealed(grid, curFog, cell)) revealed += cell
            } else {
                if (!nextDefaultHidden) revealed += allCells
            }

            fun resolveGridFogTarget(target: JsonObject, label: String): Set<Cell> {
                if ((target["all"] as? JsonPrimitive)?.booleanOrNull == true) return allCells
                target.str("zone")?.let { zid ->
                    val z = BoardMap.zones(grid, layer).firstOrNull { it.id == zid }
                        ?: throw BoardOpException("$label：图层 \"$layerId\" 没有区域 \"$zid\"。")
                    return z.cells
                }
                return BoardMap.select(grid, target)
                    ?: throw BoardOpException("$label 缺少合法选区（from/to、cells、disk、zone 或 all:true）。")
            }
            reveals.forEachIndexed { i, t -> revealed += resolveGridFogTarget(t, "reveal[$i]") }
            covers.forEachIndexed { i, t -> revealed -= resolveGridFogTarget(t, "cover[$i]") }

            val exceptions = if (nextDefaultHidden) revealed else (allCells - revealed)
            BoardMap.packGridFog(grid, exceptions, defaultHidden = nextDefaultHidden, enabled = nextEnabled)
        } else {
            val shapes = if (reset) {
                mutableListOf()
            } else {
                (curFog?.get("shapes") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.toMutableList()
            }
            fun normalizeFreeShape(raw: JsonObject, op: String, label: String): JsonObject {
                if ((raw["all"] as? JsonPrimitive)?.booleanOrNull == true) {
                    return JsonObject(
                        mapOf(
                            "op" to JsonPrimitive(op),
                            "kind" to JsonPrimitive("rect"),
                            "x" to JsonPrimitive(0),
                            "y" to JsonPrimitive(0),
                            "width" to JsonPrimitive(grid.worldWidth),
                            "height" to JsonPrimitive(grid.worldHeight),
                        ),
                    )
                }
                raw.str("zone")?.let { zid ->
                    val z = BoardMap.freeZones(layer).firstOrNull { it.id == zid }
                        ?: throw BoardOpException("$label：自由画布图层 \"$layerId\" 没有区域 \"$zid\"。")
                    return zoneToFogShape(z.raw, op)
                        ?: throw BoardOpException("$label：区域 \"$zid\" 缺少有效几何。")
                }
                val kind = raw.str("kind") ?: when {
                    raw["center"] != null && raw["radius"] != null -> "circle"
                    raw["points"] != null || raw["polygon"] != null -> "polygon"
                    raw["x"] != null || raw["from"] != null || raw["rect"] != null -> "rect"
                    else -> throw BoardOpException("$label 缺少 kind（circle、rect、polygon）或 zone/all。")
                }
                return JsonObject(raw + mapOf("op" to JsonPrimitive(op), "kind" to JsonPrimitive(kind)))
            }
            reveals.forEachIndexed { i, s -> shapes += normalizeFreeShape(s, "reveal", "reveal[$i]") }
            covers.forEachIndexed { i, s -> shapes += normalizeFreeShape(s, "cover", "cover[$i]") }
            val fogMap = linkedMapOf<String, JsonElement>(
                "enabled" to JsonPrimitive(nextEnabled),
                "defaultHidden" to JsonPrimitive(nextDefaultHidden),
                "shapes" to JsonArray(shapes),
            )
            if (!reset && curFog != null) {
                for (legacyKey in listOf("revealedRects", "revealedPolygons", "revealedCircles")) {
                    curFog[legacyKey]?.let { fogMap[legacyKey] = it }
                }
            }
            JsonObject(fogMap).also { built ->
                BoardMap.validateFog(grid, built)?.let { throw BoardOpException(it) }
            }
        }

        val nextLayer = JsonObject(layer + ("fog" to nextFog))
        val desc = buildString {
            append("已更新图层 \"$layerId\" 的战争迷雾（${if (nextEnabled) "开启" else "关闭"}，")
            if (!grid.free) {
                var revCount = 0
                for (r in 0 until grid.rows) for (c in 0 until grid.cols) {
                    if (BoardMap.isCellRevealed(grid, nextFog, Cell(c, r))) revCount++
                }
                append("已揭开 $revCount/${grid.cellCount} 格")
            } else {
                val shapeCount = (nextFog["shapes"] as? JsonArray)?.size ?: 0
                append("共 $shapeCount 个形状")
            }
            append("）。")
        }
        return TransactPlan(listOf(setContent(map, withLayer(map, layerId, nextLayer))), desc)
    }

    private fun zoneToFogShape(zone: JsonObject, op: String): JsonObject? {
        val poly = zone["polygon"] ?: zone["points"]
        if (poly is JsonArray && poly.size >= 3) {
            return JsonObject(mapOf("op" to JsonPrimitive(op), "kind" to JsonPrimitive("polygon"), "points" to poly))
        }
        val circleSrc = (zone["circle"] as? JsonObject) ?: zone
        if (circleSrc["center"] != null && circleSrc["radius"] != null) {
            return JsonObject(
                mapOf(
                    "op" to JsonPrimitive(op),
                    "kind" to JsonPrimitive("circle"),
                    "center" to circleSrc["center"]!!,
                    "radius" to circleSrc["radius"]!!,
                ),
            )
        }
        val rectSrc = (zone["rect"] as? JsonObject) ?: zone
        if (rectSrc["x"] != null && rectSrc["y"] != null && rectSrc["width"] != null && rectSrc["height"] != null) {
            return JsonObject(
                mapOf(
                    "op" to JsonPrimitive(op),
                    "kind" to JsonPrimitive("rect"),
                    "x" to rectSrc["x"]!!,
                    "y" to rectSrc["y"]!!,
                    "width" to rectSrc["width"]!!,
                    "height" to rectSrc["height"]!!,
                ),
            )
        }
        if (rectSrc["from"] != null && rectSrc["to"] != null) {
            return JsonObject(
                mapOf(
                    "op" to JsonPrimitive(op),
                    "kind" to JsonPrimitive("rect"),
                    "from" to rectSrc["from"]!!,
                    "to" to rectSrc["to"]!!,
                ),
            )
        }
        return null
    }

    private fun checkStyle(style: JsonObject, where: String) {
        style.str("fill")?.let { if (it !in BoardMap.FILL_TOKENS && !BoardSafeCss.isValidValue(it)) throw BoardOpException("$where 的 fill \"$it\" 无效，可用语义色 ${BoardMap.FILL_TOKENS.joinToString("、")} 或 #RRGGBB(AA)。") }
        style.str("color")?.let { if (!BoardSafeCss.isValidValue(it)) throw BoardOpException("$where 的 color \"$it\" 未通过安全 CSS 检查。") }
        style.str("pattern")?.let { if (it !in BoardMap.PATTERNS) throw BoardOpException("$where 的 pattern \"$it\" 无效，可用：${BoardMap.PATTERNS.joinToString("、")}") }
        style.str("preset")?.let { if (it !in BoardMap.EDGE_PRESETS) throw BoardOpException("$where 的 preset \"$it\" 无效，可用：${BoardMap.EDGE_PRESETS.keys.joinToString("、")}") }
        style.str("passable")?.let { if (BoardMap.Passable.of(it) == null) throw BoardOpException("$where 的 passable \"$it\" 无效。") }
    }

    private fun regrid(snapshot: BoardSnapshot, map: MapRef, obj: JsonObject): TransactPlan<String> {
        val layer = targetLayer(map, snapshot.state, obj)
        val layerId = layer.id()!!
        val gridPatch = obj["grid"] as? JsonObject ?: JsonObject(emptyMap())
        gridPatch.str("type")?.let {
            if (it !in setOf("square", "hex", "free")) throw BoardOpException("grid.type 只能是 square、hex 或 free。")
        }
        obj.str("parent")?.let { p ->
            if (p.isNotBlank() && !BoardIdentifiers.isSafeAssetId(p)) throw BoardOpException("parent \"$p\" 无效。")
        }
        val rawMap = layer.toMutableMap()
        obj["cols"]?.let { rawMap["cols"] = it }
        obj["rows"]?.let { rawMap["rows"] = it }
        (obj["worldBounds"] as? JsonObject)?.let { rawMap["worldBounds"] = it }
        obj["parent"]?.let { p ->
            val s = (p as? JsonPrimitive)?.contentOrNull?.trim()
            if (s.isNullOrEmpty() || p is JsonNull) rawMap.remove("parent") else rawMap["parent"] = JsonPrimitive(s)
        }
        if (gridPatch.isNotEmpty()) {
            rawMap["grid"] = JsonObject(((layer["grid"] as? JsonObject) ?: JsonObject(emptyMap())) + gridPatch)
        }
        val raw = JsonObject(rawMap)
        val grid = BoardMap.parseGrid(raw)
        val oldGrid = BoardMap.parseGrid(layer)
        val modeChanged = grid.free != oldGrid.free
        val shapeChanged = modeChanged || grid.hex != oldGrid.hex || grid.pointy != oldGrid.pointy || grid.odd != oldGrid.odd
        var dropped = 0

        val nextLayerMap = raw.toMutableMap()
        nextLayerMap["cols"] = JsonPrimitive(grid.cols)
        nextLayerMap["rows"] = JsonPrimitive(grid.rows)
        val typeWire = when {
            grid.free -> "free"
            grid.hex -> "hex"
            else -> "square"
        }
        nextLayerMap["grid"] = JsonObject(mapOf("type" to JsonPrimitive(typeWire)) + ((raw["grid"] as? JsonObject) ?: JsonObject(emptyMap())))

        if (grid.free) {
            nextLayerMap["worldBounds"] = JsonObject(
                mapOf(
                    "width" to JsonPrimitive(round2(grid.worldWidth)),
                    "height" to JsonPrimitive(round2(grid.worldHeight)),
                ),
            )
            if (!oldGrid.free) {
                // Grid -> Free (10-12): convert grid zones into world-coord rect zones; drop grid cells/edges/rules.
                val convertedZones = BoardMap.zones(oldGrid, layer).map { z ->
                    val pts = z.cells.map { BoardMap.cellCenter(oldGrid, it) }
                    val minX = (pts.minOf { it.first } - oldGrid.pad[0] - oldGrid.cellSize / 2.0).coerceIn(0.0, grid.worldWidth)
                    val minY = (pts.minOf { it.second } - oldGrid.pad[1] - oldGrid.cellHeight / 2.0).coerceIn(0.0, grid.worldHeight)
                    val maxX = (pts.maxOf { it.first } - oldGrid.pad[0] + oldGrid.cellSize / 2.0).coerceIn(minX + 1.0, grid.worldWidth)
                    val maxY = (pts.maxOf { it.second } - oldGrid.pad[1] + oldGrid.cellHeight / 2.0).coerceIn(minY + 1.0, grid.worldHeight)
                    JsonObject(
                        mapOf(
                            "id" to JsonPrimitive(z.id),
                            "label" to JsonPrimitive(z.label),
                            "x" to JsonPrimitive(round2(minX)),
                            "y" to JsonPrimitive(round2(minY)),
                            "width" to JsonPrimitive(round2(maxX - minX)),
                            "height" to JsonPrimitive(round2(maxY - minY)),
                        ),
                    )
                }
                nextLayerMap["zones"] = JsonArray(convertedZones)
                nextLayerMap.remove("rules")
                nextLayerMap.remove("cells")
                nextLayerMap.remove("edges")
                nextLayerMap.remove("fog")
            }
        } else {
            nextLayerMap.remove("worldBounds")
            if (oldGrid.free) {
                nextLayerMap.remove("vectors")
                nextLayerMap.remove("fog")
            }
            val cells = (raw["cells"] as? JsonObject).orEmpty().filter { (k, _) ->
                (BoardMap.parseCellKey(k)?.let(grid::inBounds) == true).also { if (!it) dropped++ }
            }
            val edges = (raw["edges"] as? JsonObject).orEmpty().mapNotNull { (k, v) ->
                BoardMap.normalizeEdgeKey(grid, k)?.let { it to v } ?: run { dropped++; null }
            }.toMap()
            val zones = (raw["zones"] as? JsonArray).orEmpty().filter { z ->
                (!BoardMap.select(grid, z as? JsonObject ?: JsonObject(emptyMap())).isNullOrEmpty()).also { if (!it) dropped++ }
            }
            nextLayerMap["cells"] = JsonObject(cells)
            nextLayerMap["edges"] = JsonObject(edges)
            nextLayerMap["zones"] = JsonArray(zones)
        }

        val nextLayer = JsonObject(nextLayerMap)
        val ops = mutableListOf<BoardOp>(setContent(map, withLayer(map, layerId, nextLayer)))
        var moved = 0
        val all = markers(map, snapshot.state)
        val firstId = map.layers.firstOrNull()?.id()
        val fixed = all.map { m ->
            val onLayer = (m.str("layer") ?: firstId) == layerId
            if (!onLayer) return@map m
            val needsConvert = modeChanged ||
                (!grid.free && (BoardMap.markerCell(m)?.let(grid::inBounds) != true || m["x"] != null || m["y"] != null)) ||
                (grid.free && (m.num("x")?.let { it !in 0.0..grid.worldWidth } != false || m.num("y")?.let { it !in 0.0..grid.worldHeight } != false || m["col"] != null || m["row"] != null))
            if (needsConvert) {
                moved++
                BoardMap.convertMarkerCoordinates(m, oldGrid, grid, layerId)
            } else {
                m
            }
        }
        if (moved > 0) {
            ops += BoardOp.StateMerge(BoardMap.patchAtPath(snapshot.state, map.markersPath, JsonArray(fixed)))
        }
        val diagnostics = buildList {
            if (dropped > 0) add(info("MAP_CLIPPED", "有 $dropped 项单格、单边或区域落在新网格外，已删除。"))
            if (moved > 0) add(info("MAP_UNITS_MOVED", "有 $moved 个单位已按新坐标系换算或夹回边界内。"))
            if (shapeChanged) add(info("MAP_SHAPE", "地图形态已切换，请用 $QUERY(kind=\"describe\") 检查效果。"))
        }
        val shapeDesc = when {
            grid.free -> "自由画布 ${grid.worldWidth.roundToInt()}×${grid.worldHeight.roundToInt()}"
            grid.hex -> "六边形 ${grid.cols}×${grid.rows}"
            else -> "方格 ${grid.cols}×${grid.rows}"
        }
        return TransactPlan(ops, "图层 \"$layerId\" 现在是 $shapeDesc。", diagnostics)
    }

    private fun JsonObject?.orEmpty(): JsonObject = this ?: JsonObject(emptyMap())

    private fun addLayer(map: MapRef, obj: JsonObject): TransactPlan<String> {
        val raw = obj["layer"] as? JsonObject ?: throw BoardOpException("layer_add 需要 layer 对象。")
        val layer = normalizeLayer(raw, 0)
        if (map.layer(layer.id()) != null) throw BoardOpException("图层 \"${layer.id()}\" 已经存在。")
        if (map.layers.size >= BoardMap.MAX_LAYERS) throw BoardOpException("最多 ${BoardMap.MAX_LAYERS} 个图层。")
        val node = JsonObject(map.node + ("layers" to JsonArray(map.layers + layer)))
        return TransactPlan(listOf(setContent(map, node)), "已添加图层 \"${layer.id()}\"。")
    }

    private fun removeLayer(snapshot: BoardSnapshot, map: MapRef, obj: JsonObject): TransactPlan<String> {
        val layerId = obj.str("layerId")?.takeIf { map.layer(it) != null } ?: throw BoardOpException("没有图层 \"${obj.str("layerId")}\"。")
        if (map.layers.size == 1) throw BoardOpException("这是最后一个图层，不能删除。")
        val firstId = map.layers.first().id()
        val ops = mutableListOf<BoardOp>(setContent(map, withLayer(map, layerId, null)))
        val all = markers(map, snapshot.state)
        val kept = all.filter { (it.str("layer") ?: firstId) != layerId }
        if (kept.size != all.size) {
            val keptIds = kept.mapNotNull { it.id() }.toSet()
            val keptPaths = paths(map, snapshot.state).filter { it.str("from") in keptIds && it.str("to") in keptIds }
            val updates = mutableListOf<Pair<List<String>, JsonElement>>(
                map.markersPath to JsonArray(kept),
                map.pathsPath to JsonArray(keptPaths),
            )
            val curId = (BoardMap.readPath(snapshot.state, map.currentPath) as? JsonPrimitive)?.contentOrNull
            if (curId != null && curId !in keptIds) updates += map.currentPath to JsonNull
            ops += BoardOp.StateMerge(BoardMap.patchAtPaths(snapshot.state, updates))
        }
        return TransactPlan(ops, "已删除图层 \"$layerId\"，连同其上的 ${all.size - kept.size} 个单位。")
    }

    // ---------- board_map_units ----------

    private fun unitsTool(draft: BoardDraftContext) = Tool(
        name = UNITS,
        description = "在地图（网格或自由画布）上放置、移动、删除单位和路径，设置焦点单位。每轮剧情的位置变化用它。",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    putJsonObject("panelId") { put("type", "string"); put("description", "地图面板编号") }
                    putJsonObject("upsert") {
                        put("type", "array")
                        putJsonObject("items") { put("type", "object") }
                        put("description", "按 id 新增或修改单位：{id, entityId, at:[列,行] 或自由画布 [x,y] 或 zone:\"区域id\", layer, offsetX, offsetY, icon, label, kind, facing, hidden, childMap}。只写要改的字段，写 null 清除；childMap 可写图层 id 或 {panelId?, layerId}。")
                    }
                    putJsonObject("remove") { put("type", "array"); putJsonObject("items") { put("type", "string") }; put("description", "要删除的单位 id") }
                    putJsonObject("paths") {
                        put("type", "object")
                        put("description", "{upsert:[{id, from, to, via:[[列,行]|[x,y]...], smooth?, style, color, label}], remove:[id]}；from/to 是单位 id")
                    }
                    putJsonObject("current") { put("type", "string"); put("description", "焦点单位 id（通常是主角），空字符串表示清除") }
                    putJsonObject("layer") { put("type", "string"); put("description", "同时切换显示的图层") }
                },
                required = listOf("panelId"),
            )
        },
        execute = { args ->
            val obj = args as? JsonObject ?: return@Tool listOf(UIMessagePart.Text("未应用：参数必须是对象。"))
            val icons = draft.availableIcons()
            reply(draft.transact { snapshot, readBlob -> units(snapshot, loadMap(snapshot, readBlob, obj.panelIdArg()), obj, icons) })
        },
    )

    private fun units(snapshot: BoardSnapshot, map: MapRef, obj: JsonObject, icons: Map<String, Set<String>>): TransactPlan<String> {
        val state = snapshot.state
        val entities = state["_entities"] as? JsonObject
        val diagnostics = mutableListOf<BoardDiagnostic>()
        val firstId = map.layers.firstOrNull()?.id()
        val activeId = map.activeLayerId(state)
        val list = markers(map, state).toMutableList()
        var pathList = paths(map, state)
        val updates = mutableListOf<Pair<List<String>, JsonElement>>()
        val done = mutableListOf<String>()

        (obj["upsert"] as? JsonArray)?.forEachIndexed { i, el ->
            val u = el as? JsonObject ?: throw BoardOpException("upsert[$i] 必须是对象。")
            val uid = (u.str("id") ?: u.str("entityId"))?.trim()?.takeIf { BoardIdentifiers.isSafeEntityId(it) }
                ?: throw BoardOpException("upsert[$i] 的 id 缺失或无效（不写 id 时用 entityId）。")
            val at = list.indexOfFirst { it.id() == uid }
            val prev = if (at >= 0) list[at] else null
            val layerId = u.str("layer") ?: prev?.str("layer") ?: activeId
            val layer = map.layer(layerId) ?: throw BoardOpException("upsert[$i]：没有图层 \"$layerId\"。")
            val grid = BoardMap.parseGrid(layer)
            val next = (prev ?: JsonObject(emptyMap())).toMutableMap()
            for ((k, v) in u) {
                when {
                    k in setOf("at", "zone") -> Unit
                    k == "childMap" -> {
                        BoardMap.validateChildMap(v, "upsert[$i]")
                        if (v is JsonNull) next.remove(k) else next[k] = v
                    }
                    v is JsonNull -> next.remove(k)
                    else -> next[k] = v
                }
            }
            next["id"] = JsonPrimitive(uid)
            next["layer"] = JsonPrimitive(layerId)

            if (grid.free) {
                val pt: Pair<Double, Double>? = when {
                    u["at"] != null -> BoardMap.parsePoint(u["at"]!!)
                        ?: throw BoardOpException("upsert[$i] 的 at 在自由画布上要写成 [x, y]。")
                    u.str("zone") != null -> freeZonePoint(grid, layer, u.str("zone")!!, i)
                    u["x"] != null || u["y"] != null -> {
                        val x = u.num("x")
                        val y = u.num("y")
                        if (x != null && y != null) x to y else null
                    }
                    prev != null -> BoardMap.markerWorldPoint(grid, prev)
                    else -> throw BoardOpException("新单位 \"$uid\" 需要位置：at:[x,y] 或 zone。")
                }
                if (pt == null || !grid.inWorld(pt.first, pt.second)) {
                    throw BoardOpException("单位 \"$uid\" 的位置不在自由画布 \"$layerId\" 的 ${grid.worldWidth.roundToInt()}×${grid.worldHeight.roundToInt()} 范围内。")
                }
                next["x"] = JsonPrimitive(round2(pt.first))
                next["y"] = JsonPrimitive(round2(pt.second))
                next.remove("col")
                next.remove("row")
                next.remove("offsetX")
                next.remove("offsetY")
                done += "$uid→(${round2(pt.first)},${round2(pt.second)})"
            } else {
                val cell: Cell? = when {
                    u["at"] != null -> BoardMap.parseCell(u["at"]!!) ?: throw BoardOpException("upsert[$i] 的 at 要写成 [列, 行]。")
                    u.str("zone") != null -> zoneCell(grid, layer, u.str("zone")!!, list.filter { it.id() != uid && (it.str("layer") ?: firstId) == layerId }, i)
                    u["col"] != null || u["row"] != null -> Cell((u.num("col") ?: -1.0).toInt(), (u.num("row") ?: -1.0).toInt())
                    prev != null -> BoardMap.markerCell(prev)
                    else -> throw BoardOpException("新单位 \"$uid\" 需要位置：at:[列,行] 或 zone。")
                }
                if (cell == null || !grid.inBounds(cell)) {
                    throw BoardOpException("单位 \"$uid\" 的位置 ${cell?.let { "[${it.c},${it.r}]" } ?: "缺失"} 不在图层 \"$layerId\" 的 ${grid.cols}×${grid.rows} 网格内（列 0–${grid.cols - 1}，行 0–${grid.rows - 1}）。")
                }
                next["col"] = JsonPrimitive(cell.c)
                next["row"] = JsonPrimitive(cell.r)
                next.remove("x")
                next.remove("y")
                for (k in listOf("offsetX", "offsetY")) {
                    next[k]?.let { v -> (v as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.let { next[k] = JsonPrimitive(it.coerceIn(-0.45, 0.45)) } }
                }
                if (BoardMap.cellBlocked(BoardMap.rasterize(grid, layer).cells[cell])) {
                    diagnostics += info("MAP_ON_OBSTACLE", "单位 \"$uid\" 放在了不可通行的格子 [${cell.c},${cell.r}] 上。")
                }
                done += "$uid→[${cell.c},${cell.r}]"
            }

            u.str("entityId")?.let { eid ->
                if (entities == null || eid !in entities) diagnostics += warning("MISSING_ENTITY", "单位 \"$uid\" 的 entityId \"$eid\" 还不在 state._entities 里，可以用 board_entity_upsert 补上资料。")
            }
            u.str("icon")?.takeIf { it.isNotBlank() }?.let { raw ->
                val (ref, found) = BoardIconPackValidator.resolveRef(raw, icons)
                if (found) {
                    next["icon"] = JsonPrimitive(ref)
                } else {
                    val kind = u.str("kind") ?: prev?.str("kind") ?: u.str("entityId")?.let { (entities?.get(it) as? JsonObject)?.str("kind") }
                    val fallback = BoardIconPackValidator.defaultIconForEntityKind(kind)
                    next["icon"] = JsonPrimitive(fallback)
                    diagnostics += warning("UNKNOWN_ICON", "单位 \"$uid\" 的图标 \"$raw\" 不存在，已改用 \"$fallback\"。")
                }
            }
            if (at >= 0) list[at] = JsonObject(next) else list += JsonObject(next)
        }

        val removedIds = linkedSetOf<String>()
        (obj["remove"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.forEach { rid ->
            if (list.removeAll { it.id() == rid }) {
                removedIds += rid
                done += "删除 $rid"
            } else {
                diagnostics += info("MAP_UNKNOWN_UNIT", "没有单位 \"$rid\"，跳过删除。")
            }
        }
        val counts = list.groupingBy { it.str("layer") ?: firstId }.eachCount()
        counts.entries.firstOrNull { it.value > BoardMap.MAX_UNITS_PER_LAYER }?.let {
            throw BoardOpException("图层 \"${it.key}\" 的单位超过 ${BoardMap.MAX_UNITS_PER_LAYER} 个。")
        }
        val unitById = list.mapNotNull { m -> m.id()?.let { it to m } }.toMap()
        val unitIds = unitById.keys
        (obj["paths"] as? JsonObject)?.let { p ->
            val next = pathList.toMutableList()
            (p["upsert"] as? JsonArray)?.forEachIndexed { i, el ->
                val o = el as? JsonObject ?: throw BoardOpException("paths.upsert[$i] 必须是对象。")
                val pid = o.str("id")?.takeIf { BoardIdentifiers.isSafeEntityId(it) } ?: throw BoardOpException("paths.upsert[$i] 的 id 缺失或无效。")
                val at = next.indexOfFirst { it.id() == pid }
                val merged = if (at >= 0) JsonObject(next[at] + o) else o
                for (end in listOf("from", "to")) {
                    if (merged.str(end) !in unitIds) throw BoardOpException("路径 \"$pid\" 的 $end \"${merged.str(end)}\" 不是这张地图上的单位。")
                }
                merged.str("color")?.let { if (!BoardSafeCss.isValidValue(it)) throw BoardOpException("路径 \"$pid\" 的 color 未通过安全 CSS 检查。") }
                (merged["via"] as? JsonArray)?.let { via ->
                    if (via.size > BoardMap.MAX_VECTOR_POINTS) throw BoardOpException("路径 \"$pid\" 的 via 最多 ${BoardMap.MAX_VECTOR_POINTS} 个途经点。")
                    val fromMarker = unitById[merged.str("from")]
                    val lid = fromMarker?.let { BoardMap.markerLayer(it, map.node) }
                    val pLayer = map.layer(lid)
                    if (pLayer != null) {
                        val pGrid = BoardMap.parseGrid(pLayer)
                        via.forEachIndexed { vi, ptEl ->
                            if (pGrid.free) {
                                val pt = BoardMap.parsePoint(ptEl) ?: throw BoardOpException("路径 \"$pid\" 的 via[$vi] 必须是 [x, y]。")
                                if (!pGrid.inWorld(pt.first, pt.second)) throw BoardOpException("路径 \"$pid\" 的 via[$vi] 超出自由画布范围。")
                            } else {
                                val c = BoardMap.parseCell(ptEl) ?: throw BoardOpException("路径 \"$pid\" 的 via[$vi] 必须是 [列, 行]。")
                                if (!pGrid.inBounds(c)) throw BoardOpException("路径 \"$pid\" 的 via[$vi] 超出网格范围。")
                            }
                        }
                    }
                }
                if (at >= 0) next[at] = merged else next += merged
                done += "路径 $pid"
            }
            (p["remove"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.forEach { rid -> next.removeAll { it.id() == rid } }
            pathList = next
        }
        // Paths whose ends were removed go too.
        val livePaths = pathList.filter { it.str("from") in unitIds && it.str("to") in unitIds }
        if (obj["upsert"] != null || obj["remove"] != null) updates += map.markersPath to JsonArray(list)
        if (obj["paths"] != null || livePaths.size != paths(map, state).size) updates += map.pathsPath to JsonArray(livePaths)
        val explicitCurrent = obj.str("current")
        if (explicitCurrent != null) {
            if (explicitCurrent.isNotEmpty() && explicitCurrent !in unitIds) {
                throw BoardOpException("current \"$explicitCurrent\" 不是这张地图上的单位。")
            }
            updates += map.currentPath to if (explicitCurrent.isEmpty()) JsonNull else JsonPrimitive(explicitCurrent)
            done += "焦点 ${explicitCurrent.ifEmpty { "清除" }}"
        } else if (removedIds.isNotEmpty()) {
            val curId = (BoardMap.readPath(state, map.currentPath) as? JsonPrimitive)?.contentOrNull
            if (curId != null && curId in removedIds) updates += map.currentPath to JsonNull
        }
        obj.str("layer")?.let { lid ->
            if (map.layer(lid) == null) throw BoardOpException("没有图层 \"$lid\"。")
            updates += map.layerPath to JsonPrimitive(lid)
            done += "显示图层 $lid"
        }
        if (updates.isEmpty()) throw BoardOpException("没有要改的内容：写 upsert、remove、paths、current 或 layer。")
        val unitsBytes = JsonInstant.encodeToString(JsonArray.serializer(), JsonArray(list)).toByteArray().size
        if (unitsBytes > BoardMap.MAX_UNITS_BYTES) {
            throw BoardOpException("这张地图的单位数据会达到 ${unitsBytes / 1024} KB，超过 ${BoardMap.MAX_UNITS_BYTES / 1024} KB。请删掉不再出场的单位，或把长描述放进实体资料。")
        }
        val patch = BoardMap.patchAtPaths(state, updates)
        return TransactPlan(listOf(BoardOp.StateMerge(patch)), "已更新地图 \"${map.panelId}\"：${done.joinToString("，")}。", diagnostics)
    }

    private fun zoneCell(grid: BoardMap.Grid, layer: JsonObject, zoneId: String, others: List<JsonObject>, idx: Int): Cell {
        val zone = BoardMap.zones(grid, layer).firstOrNull { it.id == zoneId }
            ?: throw BoardOpException("upsert[$idx]：这个图层没有区域 \"$zoneId\"。现有区域：${BoardMap.zones(grid, layer).joinToString("、") { it.id }}")
        val raster = BoardMap.rasterize(grid, layer)
        val taken = others.mapNotNull(BoardMap::markerCell).toSet()
        val cx = zone.cells.map { BoardMap.cellCenter(grid, it).first }.average()
        val cy = zone.cells.map { BoardMap.cellCenter(grid, it).second }.average()
        val ordered = zone.cells.sortedWith(compareBy({ it in taken }, { BoardMap.cellBlocked(raster.cells[it]) }, {
            val (x, y) = BoardMap.cellCenter(grid, it)
            hypot(x - cx, y - cy)
        }, { it.r }, { it.c }))
        return ordered.first()
    }

    private fun freeZonePoint(grid: BoardMap.Grid, layer: JsonObject, zoneId: String, idx: Int): Pair<Double, Double> {
        val zones = BoardMap.freeZones(layer)
        val zone = zones.firstOrNull { it.id == zoneId }
            ?: throw BoardOpException("upsert[$idx]：这个自由画布图层没有区域 \"$zoneId\"。现有区域：${zones.joinToString("、") { it.id }}")
        return BoardMap.zoneInteriorPoint(zone.raw, grid)
            ?: throw BoardOpException("upsert[$idx]：区域 \"$zoneId\" 无法计算内部落点。")
    }

    // ---------- board_map_query ----------

    private fun queryTool(draft: BoardDraftContext) = Tool(
        name = QUERY,
        description = "查看地图（网格或自由画布）：describe 列出图层、地形锁、迷雾、区域、图元、门和单位位置；path 算步行路线或自由画布直线障碍；near 列出某点附近的单位和区域。不会修改看板。",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    putJsonObject("panelId") { put("type", "string") }
                    putJsonObject("kind") { put("type", "string"); put("description", "describe、path 或 near") }
                    putJsonObject("layerId") { put("type", "string"); put("description", "describe 用；不写就是当前图层") }
                    putJsonObject("from") { put("description", "单位 id、实体 id、区域 id 或坐标 [列,行] / [x,y]") }
                    putJsonObject("to") { put("description", "path 用，写法同 from") }
                    putJsonObject("radius") { put("type", "integer"); put("description", "near 用，格数（自由画布按格距换算），默认 3") }
                },
                required = listOf("panelId", "kind"),
            )
        },
        execute = { args ->
            val obj = args as? JsonObject ?: return@Tool listOf(UIMessagePart.Text("未应用：参数必须是对象。"))
            val text = try {
                val snapshot = draft.currentSnapshot()
                val map = loadMap(snapshot, draft::readBlob, obj.panelIdArg())
                when (obj.str("kind")) {
                    "describe" -> describe(snapshot.state, map, obj)
                    "path" -> pathQuery(snapshot.state, map, obj)
                    "near" -> nearQuery(snapshot.state, map, obj)
                    else -> throw BoardOpException("kind 只能是 describe、path 或 near。")
                }
            } catch (e: BoardOpException) {
                "查询失败：${e.message}"
            }
            listOf(UIMessagePart.Text(text))
        },
    )

    private class Located(
        val layer: JsonObject,
        val grid: BoardMap.Grid,
        val cell: Cell?,
        val point: Pair<Double, Double>,
        val name: String,
    )

    private fun locate(state: JsonObject, map: MapRef, ref: JsonElement?, defaultLayer: JsonObject): Located {
        val entities = state["_entities"] as? JsonObject
        val firstId = map.layers.firstOrNull()?.id()
        if (ref is JsonArray) {
            val grid = BoardMap.parseGrid(defaultLayer)
            if (grid.free) {
                val pt = BoardMap.parsePoint(ref) ?: throw BoardOpException("自由画布坐标要写成 [x, y]。")
                if (!grid.inWorld(pt.first, pt.second)) throw BoardOpException("(${round2(pt.first)},${round2(pt.second)}) 不在画布范围内。")
                return Located(defaultLayer, grid, null, pt, "(${round2(pt.first)},${round2(pt.second)})")
            }
            val cell = BoardMap.parseCell(ref) ?: throw BoardOpException("坐标要写成 [列, 行]。")
            if (!grid.inBounds(cell)) throw BoardOpException("[${cell.c},${cell.r}] 不在网格内。")
            return Located(defaultLayer, grid, cell, BoardMap.cellCenter(grid, cell), "[${cell.c},${cell.r}]")
        }
        val key = (ref as? JsonPrimitive)?.contentOrNull ?: throw BoardOpException("缺少 from / to。")
        markers(map, state).firstOrNull { it.id() == key || it.str("entityId") == key }?.let { m ->
            val layer = map.layer(m.str("layer") ?: firstId) ?: defaultLayer
            val grid = BoardMap.parseGrid(layer)
            val name = BoardMap.unitName(m, entities)
            if (grid.free) {
                val pt = BoardMap.markerWorldPoint(grid, m) ?: throw BoardOpException("单位 \"$key\" 没有世界坐标。")
                return Located(layer, grid, null, pt, name)
            }
            val cell = BoardMap.markerCell(m) ?: throw BoardOpException("单位 \"$key\" 没有坐标。")
            return Located(layer, grid, cell, BoardMap.cellCenter(grid, cell), name)
        }
        for (layer in listOf(defaultLayer) + map.layers) {
            val grid = BoardMap.parseGrid(layer)
            if (grid.free) {
                BoardMap.freeZones(layer).firstOrNull { it.id == key }?.let { z ->
                    val pt = BoardMap.zoneInteriorPoint(z.raw, grid) ?: throw BoardOpException("区域 \"$key\" 没有有效落点。")
                    return Located(layer, grid, null, pt, z.label)
                }
            } else {
                BoardMap.zones(grid, layer).firstOrNull { it.id == key }?.let { z ->
                    val cx = z.cells.map { it.c }.average()
                    val cy = z.cells.map { it.r }.average()
                    val cell = z.cells.minBy { hypot(it.c - cx, it.r - cy) }
                    return Located(layer, grid, cell, BoardMap.cellCenter(grid, cell), z.label)
                }
            }
        }
        throw BoardOpException("找不到 \"$key\"：它不是单位 id、实体 id 或区域 id。")
    }

    private fun place(zones: List<BoardMap.Zone>, cell: Cell): String =
        BoardMap.zoneOf(zones, cell)?.let { "${it.label} [${cell.c},${cell.r}]" } ?: "[${cell.c},${cell.r}]"

    private fun placeFree(layer: JsonObject, pt: Pair<Double, Double>): String =
        BoardMap.zoneOfFree(layer, pt.first, pt.second)?.let { "${it.label} (${round2(pt.first)},${round2(pt.second)})" }
            ?: "(${round2(pt.first)},${round2(pt.second)})"

    private fun compassPoints(a: Pair<Double, Double>, b: Pair<Double, Double>, sameLabel: String): String {
        if (hypot(b.first - a.first, b.second - a.second) < 1e-6) return sameLabel
        val deg = ((atan2(b.second - a.second, b.first - a.first) * 180.0 / Math.PI) + 450.0) % 360.0
        return COMPASS_8[((deg + 22.5) / 45.0).toInt() % 8]
    }

    private fun compass(grid: BoardMap.Grid, a: Cell, b: Cell): String =
        if (a == b) "同一格" else compassPoints(BoardMap.cellCenter(grid, a), BoardMap.cellCenter(grid, b), "同一格")

    private fun scaleText(layer: JsonObject, cells: Double): String {
        val scale = layer["scale"] as? JsonObject
        val per = scale?.num("perCell")
        val unit = scale?.str("unit")?.takeIf { it.isNotBlank() }
        val rounded = (cells * 10).roundToInt() / 10.0
        return if (per != null && unit != null) "约 ${((cells * per) * 10).roundToInt() / 10.0} $unit（$rounded 格）" else "$rounded 格"
    }

    private fun straightCells(grid: BoardMap.Grid, a: Cell, b: Cell): Double {
        val (x0, y0) = BoardMap.cellCenter(grid, a)
        val (x1, y1) = BoardMap.cellCenter(grid, b)
        return hypot(x1 - x0, y1 - y0) / (grid.cellSize + grid.gap)
    }

    private fun formatChildMap(cm: JsonElement?): String? = when (cm) {
        is JsonPrimitive -> cm.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        is JsonObject -> listOfNotNull(cm.str("panelId"), cm.str("layerId")).joinToString("/").takeIf { it.isNotBlank() }
        else -> null
    }

    private fun describe(state: JsonObject, map: MapRef, obj: JsonObject): String {
        val layer = targetLayer(map, state, obj)
        val layerId = layer.id()!!
        val grid = BoardMap.parseGrid(layer)
        val entities = state["_entities"] as? JsonObject
        val firstId = map.layers.firstOrNull()?.id()
        val units = markers(map, state).filter { (it.str("layer") ?: firstId) == layerId }
        val locked = BoardMap.isTerrainLocked(map.node)
        val parentId = layer.str("parent")?.takeIf { it.isNotBlank() }
        val fogEnabled = BoardMap.isFogEnabled(layer)
        val fog = layer["fog"] as? JsonObject

        return buildString {
            append("地图 \"${map.panelId}\"")
            if (locked) append("（terrainLocked=true）")
            appendLine("。图层：${map.layers.joinToString("、") { l -> (l.id() ?: "") + (if (l.id() == map.activeLayerId(state)) "（显示中）" else "") }}")
            val scaleInfo = (layer["scale"] as? JsonObject)?.let { s -> "每格 ${s.num("perCell") ?: "?"} ${s.str("unit").orEmpty()}。" }.orEmpty()
            val parentInfo = if (parentId != null) "上级图层：$parentId。" else ""
            if (grid.free) {
                appendLine("图层 \"$layerId\"：自由画布 ${grid.worldWidth.roundToInt()}×${grid.worldHeight.roundToInt()}（格距 ${grid.cellSize.roundToInt()}px）。$scaleInfo$parentInfo")
                if (fogEnabled && fog != null) {
                    val dh = (fog["defaultHidden"] as? JsonPrimitive)?.booleanOrNull ?: true
                    val shapeCount = (fog["shapes"] as? JsonArray)?.size ?: 0
                    appendLine("战争迷雾：已开启（默认${if (dh) "隐藏" else "可见"}，$shapeCount 个形状）。")
                }
                val vecs = (layer["vectors"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                if (vecs.isNotEmpty()) {
                    appendLine(
                        "矢量图元（${vecs.size} 个）：" + vecs.take(20).joinToString("；") { v ->
                            val lbl = v.str("label")?.takeIf { it.isNotBlank() }?.let { "「$it」" }.orEmpty()
                            val pass = BoardMap.vectorPassable(v)
                            val passNote = if (pass != BoardMap.Passable.OPEN) "[${pass.wire}]" else ""
                            "${v.id() ?: "?"}$lbl(${v.str("kind") ?: "?"})$passNote"
                        } + if (vecs.size > 20) " …" else "",
                    )
                }
                val fZones = BoardMap.freeZones(layer)
                if (fZones.isNotEmpty()) appendLine("区域：" + fZones.joinToString("；") { "${it.id}「${it.label}」" })
                if (units.isEmpty()) appendLine("单位：无") else appendLine(
                    "单位：" + units.joinToString("；") { m ->
                        val pt = BoardMap.markerWorldPoint(grid, m)
                        val cm = formatChildMap(m["childMap"])?.let { "→子图:$it" }.orEmpty()
                        val hid = if ((m["hidden"] as? JsonPrimitive)?.booleanOrNull == true) "（隐藏）" else ""
                        "${m.id()}「${BoardMap.unitName(m, entities)}」在 ${pt?.let { placeFree(layer, it) } ?: "?"}$cm$hid"
                    },
                )
                (BoardMap.readPath(state, map.currentPath) as? JsonPrimitive)?.contentOrNull?.let { appendLine("焦点单位：$it") }
            } else {
                val raster = BoardMap.rasterize(grid, layer)
                val zones = BoardMap.zones(grid, layer)
                val shape = if (grid.hex) "六边形（${if (grid.pointy) "尖顶" else "平顶"}）" else "方格"
                appendLine("图层 \"$layerId\"：$shape ${grid.cols} 列 × ${grid.rows} 行，坐标 [列,行] 从 0 开始。$scaleInfo$parentInfo")
                if (fogEnabled && fog != null) {
                    var rev = 0
                    for (r in 0 until grid.rows) for (c in 0 until grid.cols) {
                        if (BoardMap.isCellRevealed(grid, fog, Cell(c, r))) rev++
                    }
                    val pct = if (grid.cellCount > 0) (rev * 100) / grid.cellCount else 0
                    appendLine("战争迷雾：已开启（已揭开 $rev/${grid.cellCount} 格，$pct%）。")
                }
                if (zones.isNotEmpty()) appendLine("区域：" + zones.joinToString("；") { "${it.id}「${it.label}」${it.cells.size} 格" })
                val doors = raster.edges.entries.filter { it.value.str("preset")?.startsWith("door") == true }
                if (doors.isNotEmpty()) {
                    appendLine("门：" + doors.take(20).joinToString("；") { (k, v) ->
                        val st = when (v.str("preset")) { "door_open" -> "开着"; "door_closed" -> "关着"; else -> "锁着" }
                        val between = BoardMap.edgeCells(grid, k)?.toList()?.filter(grid::inBounds)?.joinToString("/") { place(zones, it) }.orEmpty()
                        "$k $st（$between）"
                    } + if (doors.size > 20) " …共 ${doors.size} 扇" else "")
                }
                if (units.isEmpty()) appendLine("单位：无") else appendLine("单位：" + units.joinToString("；") { m ->
                    val cm = formatChildMap(m["childMap"])?.let { "→子图:$it" }.orEmpty()
                    val hid = if ((m["hidden"] as? JsonPrimitive)?.booleanOrNull == true) "（隐藏）" else ""
                    "${m.id()}「${BoardMap.unitName(m, entities)}」在 ${BoardMap.markerCell(m)?.let { place(zones, it) } ?: "?"}$cm$hid"
                })
                (BoardMap.readPath(state, map.currentPath) as? JsonPrimitive)?.contentOrNull?.let { appendLine("焦点单位：$it") }
                if (!grid.hex && grid.cellCount <= 600) {
                    appendLine("字符画（# 墙，+ 门，= 锁着的门，~ 矮墙，: 栅栏或玻璃，. 地面，X 障碍，字母是单位）：")
                    append(ascii(grid, raster, units, entities))
                }
            }
        }.trimEnd()
    }

    /** Text picture of a square layer: cells at odd positions, edges between them. */
    private fun ascii(grid: BoardMap.Grid, raster: BoardMap.Raster, units: List<JsonObject>, entities: JsonObject?): String {
        val w = grid.cols * 2 + 1
        val h = grid.rows * 2 + 1
        val canvas = Array(h) { CharArray(w) { ' ' } }
        fun edgeChar(key: String, vertical: Boolean): Char {
            val style = raster.edges[key] ?: return ' '
            return when (style.str("preset")) {
                "hidden", "dashed", "dotted" -> ' '
                "door_open", "door_closed" -> '+'
                "door_locked" -> '='
                "wall_half" -> '~'
                "fence", "glass" -> ':'
                else -> if (vertical) '|' else '-'
            }.let { if (it == '|' || it == '-') '#' else it }
        }
        for (r in 0 until grid.rows) for (c in 0 until grid.cols) {
            canvas[r * 2 + 1][c * 2 + 1] = if (BoardMap.cellBlocked(raster.cells[Cell(c, r)])) 'X' else '.'
        }
        for (r in 0..grid.rows) for (c in 0 until grid.cols) canvas[r * 2][c * 2 + 1] = edgeChar("h:$r:$c", false)
        for (r in 0 until grid.rows) for (c in 0..grid.cols) canvas[r * 2 + 1][c * 2] = edgeChar("v:$r:$c", true)
        for (r in 0..grid.rows) for (c in 0..grid.cols) {
            val around = listOfNotNull(
                canvas.getOrNull(r * 2)?.getOrNull(c * 2 - 1), canvas.getOrNull(r * 2)?.getOrNull(c * 2 + 1),
                canvas.getOrNull(r * 2 - 1)?.getOrNull(c * 2), canvas.getOrNull(r * 2 + 1)?.getOrNull(c * 2),
            )
            if (around.any { it != ' ' && it != '.' && it != 'X' }) canvas[r * 2][c * 2] = '#'
        }
        val legend = mutableListOf<String>()
        units.forEach { m ->
            val cell = BoardMap.markerCell(m)?.takeIf(grid::inBounds) ?: return@forEach
            val name = BoardMap.unitName(m, entities)
            val ch = name.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar() ?: '@'
            canvas[cell.r * 2 + 1][cell.c * 2 + 1] = if (ch.code < 128) ch else '@'
            legend += "${canvas[cell.r * 2 + 1][cell.c * 2 + 1]}=$name"
        }
        return canvas.joinToString("\n") { String(it).trimEnd() } + if (legend.isNotEmpty()) "\n" + legend.distinct().joinToString("，") else ""
    }

    private fun pathQuery(state: JsonObject, map: MapRef, obj: JsonObject): String {
        val active = targetLayer(map, state, JsonObject(emptyMap()))
        val a = locate(state, map, obj["from"], active)
        val b = locate(state, map, obj["to"], a.layer)
        if (a.layer.id() != b.layer.id()) return "${a.name} 在图层 \"${a.layer.id()}\"，${b.name} 在图层 \"${b.layer.id()}\"，不在同一图层，无法计算路线。"

        if (a.grid.free) {
            val distPx = hypot(b.point.first - a.point.first, b.point.second - a.point.second)
            val cells = distPx / a.grid.cellSize
            val straight = scaleText(a.layer, cells)
            val dir = compassPoints(a.point, b.point, "同位")
            val blockers = (a.layer["vectors"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.filter { vec ->
                val p = BoardMap.vectorPassable(vec)
                (p == BoardMap.Passable.BLOCKED || p == BoardMap.Passable.DOOR_LOCKED) &&
                    BoardMap.segmentIntersectsVector(a.point.first, a.point.second, b.point.first, b.point.second, vec)
            }
            val fogNote = if (BoardMap.isFogEnabled(a.layer)) {
                val fog = a.layer["fog"] as? JsonObject
                val steps = max(2, ceil(distPx / (a.grid.cellSize * 0.5)).toInt()).coerceAtMost(32)
                val entersFog = (0..steps).any { s ->
                    val t = s.toDouble() / steps
                    val x = a.point.first + (b.point.first - a.point.first) * t
                    val y = a.point.second + (b.point.second - a.point.second) * t
                    !BoardMap.isPointRevealed(fog, x, y)
                }
                if (entersFog) "（注意：直线穿入未探索迷雾）" else ""
            } else {
                ""
            }
            return if (blockers.isEmpty()) {
                "${a.name} → ${b.name}：直线 $straight，方向$dir，无障碍直通。$fogNote"
            } else {
                val names = blockers.joinToString("、") { v -> v.str("label")?.takeIf { it.isNotBlank() } ?: v.id() ?: "障碍" }
                "${a.name} → ${b.name}：直线 $straight，方向$dir；被障碍阻挡：$names。$fogNote"
            }
        }

        val aCell = a.cell!!
        val bCell = b.cell!!
        val raster = BoardMap.rasterize(a.grid, a.layer)
        val zones = BoardMap.zones(a.grid, a.layer)
        val straight = scaleText(a.layer, straightCells(a.grid, aCell, bCell))
        return when (val res = BoardMap.route(a.grid, raster, aCell, bCell)) {
            is BoardMap.RouteResult.Blocked ->
                "${a.name} → ${b.name}：直线 $straight，方向${compass(a.grid, aCell, bCell)}。走不过去：" +
                    if (res.byLockedDoor) "路上的门锁着。" else "被墙或障碍隔开，没有通路。"
            is BoardMap.RouteResult.Found -> {
                val route = res.route
                val via = route.cells.mapNotNull { BoardMap.zoneOf(zones, it)?.label }
                    .fold(mutableListOf<String>()) { acc, z -> if (acc.lastOrNull() != z) acc += z; acc }
                val fogUnrevealed = if (BoardMap.isFogEnabled(a.layer)) {
                    val fog = a.layer["fog"] as? JsonObject
                    route.cells.count { !BoardMap.isCellRevealed(a.grid, fog, it) }
                } else {
                    0
                }
                buildString {
                    append("${a.name} → ${b.name}：直线 $straight，方向${compass(a.grid, aCell, bCell)}；步行 ${route.cells.size - 1} 格")
                    if (route.cost != route.cells.size - 1) append("（含翻越矮墙，代价 ${route.cost}）")
                    if (route.closedDoors > 0) append("，要经过 ${route.closedDoors} 扇关着的门")
                    append("。")
                    if (fogUnrevealed > 0) append("（注意：路线经过 $fogUnrevealed 格未探索迷雾）")
                    if (via.size > 1) append("经过：${via.joinToString(" → ")}。")
                    append("格子：${route.cells.joinToString(" ") { "[${it.c},${it.r}]" }}")
                }
            }
        }
    }

    private fun nearQuery(state: JsonObject, map: MapRef, obj: JsonObject): String {
        val active = targetLayer(map, state, JsonObject(emptyMap()))
        val origin = locate(state, map, obj["from"], active)
        val radius = (obj.num("radius") ?: 3.0).toInt().coerceIn(1, BoardMap.MAX_SIDE)
        val entities = state["_entities"] as? JsonObject
        val firstId = map.layers.firstOrNull()?.id()

        if (origin.grid.free) {
            val worldRadius = radius * origin.grid.cellSize
            val near = markers(map, state)
                .filter { (it.str("layer") ?: firstId) == origin.layer.id() }
                .mapNotNull { m -> BoardMap.markerWorldPoint(origin.grid, m)?.let { m to it } }
                .map { (m, pt) -> Triple(m, pt, hypot(pt.first - origin.point.first, pt.second - origin.point.second)) }
                .filter { it.third <= worldRadius + 1e-6 }
                .sortedBy { it.third }
            val zoneHits = BoardMap.freeZones(origin.layer).filter { z ->
                BoardMap.pointInFreeZone(z.raw, origin.point.first, origin.point.second) ||
                    BoardMap.zoneInteriorPoint(z.raw, origin.grid)?.let { pt ->
                        hypot(pt.first - origin.point.first, pt.second - origin.point.second) <= worldRadius + 1e-6
                    } == true
            }
            return buildString {
                append("${origin.name} 所在：${placeFree(origin.layer, origin.point)}。")
                if (near.isEmpty()) {
                    append("$radius 格（${worldRadius.roundToInt()}px）内没有单位。")
                } else {
                    append(
                        "$radius 格内的单位：" + near.joinToString("；") { (m, pt, distPx) ->
                            "${BoardMap.unitName(m, entities)}（${compassPoints(origin.point, pt, "同位")}，${scaleText(origin.layer, distPx / origin.grid.cellSize)}）"
                        } + "。",
                    )
                }
                if (zoneHits.isNotEmpty()) append("附近区域：${zoneHits.joinToString("、") { it.label }}。")
            }
        }

        val originCell = origin.cell!!
        val zones = BoardMap.zones(origin.grid, origin.layer)
        val near = markers(map, state)
            .filter { (it.str("layer") ?: firstId) == origin.layer.id() }
            .mapNotNull { m -> BoardMap.markerCell(m)?.let { m to it } }
            .map { (m, c) -> Triple(m, c, BoardMap.distance(origin.grid, originCell, c)) }
            .filter { it.third <= radius }
            .sortedBy { it.third }
        val zoneHits = zones.filter { z -> z.cells.any { BoardMap.distance(origin.grid, originCell, it) <= radius } }
        return buildString {
            append("${origin.name} 所在：${place(zones, originCell)}。")
            if (near.isEmpty()) append("$radius 格内没有单位。") else append("$radius 格内的单位：" + near.joinToString("；") { (m, c, _) ->
                "${BoardMap.unitName(m, entities)}（${compass(origin.grid, originCell, c)}，${scaleText(origin.layer, straightCells(origin.grid, originCell, c))}）"
            } + "。")
            if (zoneHits.isNotEmpty()) append("附近区域：${zoneHits.joinToString("、") { it.label }}。")
        }
    }

    private fun round2(v: Double): Double = round(v * 100.0) / 100.0
}
