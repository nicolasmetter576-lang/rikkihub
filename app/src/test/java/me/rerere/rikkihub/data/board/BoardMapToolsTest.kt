package me.rerere.rikkihub.data.board

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.db.entity.BoardRevisionEntity
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import me.rerere.common.prompt.PromptRegistry
import me.rerere.common.prompt.PromptTexts
import java.io.File

class BoardMapToolsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()
    private suspend fun call(draft: BoardAgent.Draft, name: String, args: String): String {
        val tool = draft.tools.first { it.name == name }
        return tool.execute(Json.parseToJsonElement(args)).filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    }

    private fun draft(base: BoardSnapshot = BoardSnapshot(), blobs: Map<String, String> = emptyMap()) =
        BoardAgent.Draft(base = base, blobs = blobs, modules = BoardModules.BUILTIN)

    private fun mapNode(draft: BoardAgent.Draft, panelId: String): JsonObject {
        val panel = draft.currentSnapshot().panels.first { it.id == panelId }
        return JsonInstant.parseToJsonElement(draft.readBlob(panel.contentHash)!!).jsonObject
    }

    private fun units(draft: BoardAgent.Draft, panelId: String): JsonObject =
        draft.currentSnapshot().state["_map_units"]!!.jsonObject[panelId]!!.jsonObject

    /** Two rooms (hall left, office right) split by a wall on column line 4 with a door at row 1. */
    private suspend fun buildHall(draft: BoardAgent.Draft, panelId: String = "map") {
        val init = call(
            draft, BuiltinMapModule_CANVAS,
            """{"action":"init","panelId":"$panelId","title":"一层","layers":[{"id":"1F","label":"一层","cols":8,"rows":4,"scale":{"perCell":2,"unit":"米"}}]}""",
        )
        assertTrue(init, init.startsWith("已新建地图"))
        val paint = call(
            draft, BuiltinMapModule_CANVAS,
            """{"action":"paint","panelId":"$panelId",
               "rules":[{"op":"rect_fill","from":[0,0],"to":[7,3],"fill":"surface-low","pattern":"tile"},
                        {"op":"rect_border","from":[0,0],"to":[7,3],"preset":"wall_thick"},
                        {"op":"edge_line","from":[4,0],"to":[4,4],"preset":"wall"}],
               "edges":[{"between":[[3,1],[4,1]],"preset":"door_open"},{"between":[[3,3],[4,3]],"preset":"door_locked"}],
               "cells":[{"at":[6,2],"tag":"桌"}],
               "zones":[{"id":"hall","label":"大厅","from":[0,0],"to":[3,3]},{"id":"office","label":"办公室","from":[4,0],"to":[7,3]}]}""",
        )
        assertTrue(paint, paint.startsWith("已修改图层"))
    }

    @Test
    fun `canvas builds terrain and the agy bridge lists the map tools`() = runBlocking {
        val d = draft()
        buildHall(d)
        val layer = mapNode(d, "map")["layers"]!!.jsonArray[0].jsonObject
        assertEquals(3, layer["rules"]!!.jsonArray.size)
        assertEquals("door_open", layer["edges"]!!.jsonObject["v:1:4"]!!.jsonObject["preset"]!!.jsonPrimitive.content)
        assertEquals("桌", layer["cells"]!!.jsonObject["6,2"]!!.jsonObject["tag"]!!.jsonPrimitive.content)

        val bad = call(d, BuiltinMapModule_CANVAS, """{"action":"paint","panelId":"map","cells":[{"at":[9,0],"fill":"ok-soft"}]}""")
        assertTrue(bad, bad.startsWith("未应用") && "列 0–7" in bad)
        val badEdge = call(d, BuiltinMapModule_CANVAS, """{"action":"paint","panelId":"map","edges":[{"between":[[0,0],[2,0]],"preset":"wall"}]}""")
        assertTrue(badEdge, badEdge.startsWith("未应用"))
        val badPreset = call(d, BuiltinMapModule_CANVAS, """{"action":"paint","panelId":"map","rules":[{"op":"rect_border","from":[0,0],"to":[1,1],"preset":"lava"}]}""")
        assertTrue(badPreset, "lava" in badPreset && badPreset.startsWith("未应用"))
        val clear = call(d, BuiltinMapModule_CANVAS, """{"action":"paint","panelId":"map","cells":[{"at":[6,2],"clear":true}]}""")
        assertTrue(clear, clear.startsWith("已修改"))
        assertNull(mapNode(d, "map")["layers"]!!.jsonArray[0].jsonObject["cells"]!!.jsonObject["6,2"])

        val exposed = AcpLocalBridge.buildExposedTools(nativeTools = AcpLocalBridge.nativeToolsToBridge(d.tools)).keys
        for (name in listOf("rk__board_map_canvas", "rk__board_map_units", "rk__board_map_query")) assertTrue("$name in $exposed", name in exposed)

        // A non-map panel with the same id is never overwritten by init.
        val textPanel = BoardSnapshot().apply(listOf(BoardOp.PanelAdd("notes", "笔记", BoardPanelType.COMPONENT, """{"type":"text","text":"x"}""", null, null, false, false, false, false))) { "" }
        val d2 = draft(textPanel.snapshot, textPanel.newBlobs)
        val clash = call(d2, BuiltinMapModule_CANVAS, """{"action":"init","panelId":"notes","layers":[{"id":"a","cols":4,"rows":4}]}""")
        assertTrue(clash, clash.startsWith("未应用") && "不是网格地图" in clash)
    }

    @Test
    fun `units merge fields, follow zones, and validate positions`() = runBlocking {
        val d = draft()
        buildHall(d)
        val out = call(
            d, BuiltinMapModule_UNITS,
            """{"panelId":"map","upsert":[
                 {"entityId":"lin","zone":"hall","icon":"hero","label":"林深"},
                 {"id":"su","entityId":"su","at":[5,1],"label":"苏婉","note":"x"},
                 {"id":"key","at":[6,3],"label":"钥匙","icon":"no_such_icon","kind":"item"}],
               "paths":{"upsert":[{"id":"p1","from":"lin","to":"su","style":"dashed"}]},
               "current":"lin"}""",
        )
        assertTrue(out, out.startsWith("已更新地图"))
        assertTrue("unknown entity warns", "MISSING_ENTITY" in out)
        assertTrue("unknown icon falls back", "UNKNOWN_ICON" in out)
        val u = units(d, "map")
        val markers = u["markers"]!!.jsonArray.map { it.jsonObject }
        val lin = markers.first { it["id"]!!.jsonPrimitive.content == "lin" }
        assertEquals("id defaults to entityId; zone placement lands inside the hall", true, lin["col"]!!.jsonPrimitive.content.toInt() in 0..3)
        assertEquals("1F", lin["layer"]!!.jsonPrimitive.content)
        assertEquals("lin", u["current"]!!.jsonPrimitive.content)

        // Moving keeps the other fields; null clears one.
        call(d, BuiltinMapModule_UNITS, """{"panelId":"map","upsert":[{"id":"su","at":[2,2],"note":null}]}""")
        val su = units(d, "map")["markers"]!!.jsonArray.map { it.jsonObject }.first { it["id"]!!.jsonPrimitive.content == "su" }
        assertEquals("苏婉", su["label"]!!.jsonPrimitive.content)
        assertEquals(2, su["col"]!!.jsonPrimitive.content.toInt())
        assertNull(su["note"])

        val outside = call(d, BuiltinMapModule_UNITS, """{"panelId":"map","upsert":[{"id":"su","at":[8,0]}]}""")
        assertTrue(outside, outside.startsWith("未应用") && "列 0–7" in outside)
        val noPos = call(d, BuiltinMapModule_UNITS, """{"panelId":"map","upsert":[{"id":"ghost"}]}""")
        assertTrue(noPos, noPos.startsWith("未应用"))
        val badPath = call(d, BuiltinMapModule_UNITS, """{"panelId":"map","paths":{"upsert":[{"id":"p2","from":"lin","to":"nobody"}]}}""")
        assertTrue(badPath, badPath.startsWith("未应用"))

        // Removing a unit drops paths that end at it.
        call(d, BuiltinMapModule_UNITS, """{"panelId":"map","remove":["su"]}""")
        assertEquals(0, units(d, "map")["paths"]!!.jsonArray.size)
    }

    @Test
    fun `query describes the map and routes through doors`() = runBlocking {
        val d = draft()
        buildHall(d)
        call(d, BuiltinMapModule_UNITS, """{"panelId":"map","upsert":[{"id":"lin","at":[1,1],"label":"Lin"},{"id":"su","at":[6,1],"label":"Su"}],"current":"lin"}""")
        val desc = call(d, BuiltinMapModule_QUERY, """{"panelId":"map","kind":"describe"}""")
        assertTrue(desc, "方格 8 列 × 4 行" in desc)
        assertTrue(desc, "大厅 [1,1]" in desc)
        assertTrue("ascii picture with door and locked door", "+" in desc && "=" in desc && "L=Lin" in desc)

        val path = call(d, BuiltinMapModule_QUERY, """{"panelId":"map","kind":"path","from":"lin","to":"su"}""")
        assertTrue(path, "步行 5 格" in path && "大厅 → 办公室" in path && "约 10.0 米" in path)

        // Close the open door: the only other door is locked.
        call(d, BuiltinMapModule_CANVAS, """{"action":"paint","panelId":"map","edges":[{"between":[[3,1],[4,1]],"preset":"wall"}]}""")
        val blocked = call(d, BuiltinMapModule_QUERY, """{"panelId":"map","kind":"path","from":[1,1],"to":"office"}""")
        assertTrue(blocked, "门锁着" in blocked)

        val near = call(d, BuiltinMapModule_QUERY, """{"panelId":"map","kind":"near","from":"su","radius":2}""")
        assertTrue(near, near.startsWith("Su 所在：办公室 [6,1]"))
        val missing = call(d, BuiltinMapModule_QUERY, """{"panelId":"nope","kind":"describe"}""")
        assertTrue(missing, missing.startsWith("查询失败"))
    }

    @Test
    fun `grid changes clip sparse data and pull units back inside`() = runBlocking {
        val d = draft()
        buildHall(d)
        call(d, BuiltinMapModule_UNITS, """{"panelId":"map","upsert":[{"id":"su","at":[7,3]}]}""")
        val out = call(d, BuiltinMapModule_CANVAS, """{"action":"grid","panelId":"map","cols":5,"rows":3}""")
        assertTrue(out, "5×3" in out && "MAP_CLIPPED" in out && "MAP_UNITS_MOVED" in out)
        val layer = mapNode(d, "map")["layers"]!!.jsonArray[0].jsonObject
        assertTrue(layer["edges"]!!.jsonObject.keys.none { it == "v:3:4" })
        val su = units(d, "map")["markers"]!!.jsonArray[0].jsonObject
        assertEquals(4, su["col"]!!.jsonPrimitive.content.toInt())
        assertEquals(2, su["row"]!!.jsonPrimitive.content.toInt())

        val hex = call(d, BuiltinMapModule_CANVAS, """{"action":"grid","panelId":"map","grid":{"type":"hex"}}""")
        assertTrue(hex, "六边形" in hex && "MAP_SHAPE" in hex)
        assertTrue("square edge keys are dropped on a hex grid", mapNode(d, "map")["layers"]!!.jsonArray[0].jsonObject["edges"]!!.jsonObject.isEmpty())
    }

    @Test
    fun `layers can be added, switched and removed with their units`() = runBlocking {
        val d = draft()
        buildHall(d)
        assertTrue(call(d, BuiltinMapModule_CANVAS, """{"action":"layer_add","panelId":"map","layer":{"id":"2F","label":"二层","cols":6,"rows":6,"grid":{"type":"hex","hexOrientation":"flat"}}}""").startsWith("已添加"))
        assertTrue(call(d, BuiltinMapModule_CANVAS, """{"action":"layer_switch","panelId":"map","layerId":"2F"}""").startsWith("已切换"))
        assertEquals("2F", units(d, "map")["layer"]!!.jsonPrimitive.content)
        call(d, BuiltinMapModule_UNITS, """{"panelId":"map","upsert":[{"id":"cat","at":[2,2]}]}""")
        assertEquals("new units go to the shown layer", "2F", units(d, "map")["markers"]!!.jsonArray[0].jsonObject["layer"]!!.jsonPrimitive.content)
        val removed = call(d, BuiltinMapModule_CANVAS, """{"action":"layer_remove","panelId":"map","layerId":"2F"}""")
        assertTrue(removed, "1 个单位" in removed)
        assertEquals(0, units(d, "map")["markers"]!!.jsonArray.size)
        val last = call(d, BuiltinMapModule_CANVAS, """{"action":"layer_remove","panelId":"map","layerId":"1F"}""")
        assertTrue(last, last.startsWith("未应用"))
    }

    @Test
    fun `user locked map panels keep terrain but still take units`() = runBlocking {
        val d = draft()
        buildHall(d)
        val snap = d.currentSnapshot()
        val blobs = snap.panels.associate { it.contentHash to d.readBlob(it.contentHash)!! }
        val locked = snap.copy(panels = snap.panels.map { it.copy(userLocked = true) })
        val ld = draft(locked, blobs)
        val paint = call(ld, BuiltinMapModule_CANVAS, """{"action":"paint","panelId":"map","cells":[{"at":[0,0],"fill":"ok-soft"}]}""")
        assertTrue(paint, paint.startsWith("未应用") && "userLocked" in paint)
        val move = call(ld, BuiltinMapModule_UNITS, """{"panelId":"map","upsert":[{"id":"lin","at":[1,1]}]}""")
        assertTrue(move, move.startsWith("已更新"))
    }

    @Test
    fun `panel ids with dots use a structural unit store`() = runBlocking {
        val d = draft()
        buildHall(d, panelId = "map.main")
        call(d, BuiltinMapModule_UNITS, """{"panelId":"map.main","upsert":[{"id":"lin","at":[1,1]}]}""")
        val store = d.currentSnapshot().state["_map_units"]!!.jsonObject
        assertNotNull(store["map.main"])
        assertNull(store["map"])
    }

    @Test
    fun `built-in map presets apply cleanly without custom binds and prompt advertises map tools`() = runBlocking {
        val assetsRoot = File("src/main/assets").takeIf { it.isDirectory } ?: File("app/src/main/assets")
        val catalog = BoardPresetRegistry(FileBoardAssetSource(assetsRoot), tempFolder.newFolder("u-map"), BoardModules.BUILTIN).ensureLoaded()
        val d = BoardAgent.Draft(BoardSnapshot(), emptyMap(), catalog, emptyMap(), BoardModules.BUILTIN)

        val listed = call(d, "board_preset_list", """{"category":"map"}""")
        val expectedIds = listOf("map.grid_floorplan", "map.hex_region", "map.micro_sketch", "map.open_nodes")
        for (id in expectedIds) {
            assertTrue("$id in $listed", id in listed)
            val panelId = id.replace('.', '_')
            val applied = call(d, "board_preset_apply", """{"presetId":"$id","panelId":"$panelId"}""")
            assertTrue("$id apply: $applied", applied.startsWith("已创建面板") && "WARNING" !in applied)
            val node = mapNode(d, panelId)
            assertTrue("$id uses default _map_units store", BoardMap.usesDefaultUnits(node))
            val moved = call(d, BuiltinMapModule_UNITS, """{"panelId":"$panelId","upsert":[{"id":"u1","at":[1,1],"label":"林深"}],"current":"u1"}""")
            assertTrue("$id units: $moved", moved.startsWith("已更新地图"))
        }
        // Hex preset accepts flat orientation and automatically uses odd-q without hexOffset param.
        val flatHex = call(d, "board_preset_apply", """{"presetId":"map.hex_region","panelId":"hex_flat","params":{"hexOrientation":"flat"}}""")
        assertTrue(flatHex, flatHex.startsWith("已创建面板"))
        val flatGrid = BoardMap.parseGrid(mapNode(d, "hex_flat")["layers"]!!.jsonArray[0].jsonObject)
        assertTrue(flatGrid.hex && !flatGrid.pointy && flatGrid.odd)

        // BoardPrompt advertises the three map tools (with agy prefix when set) and userLocked semantics.
        val sys = BoardPrompt.workerSystem("", BoardSettings(), toolPrefix = "rk__", texts = zhTexts)
        assertTrue(sys, "`rk__board_map_canvas`" in sys && "`rk__board_map_units`" in sys && "`rk__board_map_query`" in sys)
        assertTrue(sys, "userLocked=true" in sys && "[列, 行]" in sys)
    }

    @Test
    fun `paint erase writes literal null to erase rules while clear removes override`() = runBlocking {
        val d = draft()
        buildHall(d)
        val erased = call(
            d, BuiltinMapModule_CANVAS,
            """{"action":"paint","panelId":"map",
                "cells":[{"at":[1,1],"erase":true}],
                "edges":[{"between":[[3,0],[4,0]],"erase":true}]}""",
        )
        assertTrue(erased, erased.startsWith("已修改图层"))
        val layerAfterErase = mapNode(d, "map")["layers"]!!.jsonArray[0].jsonObject
        assertTrue(layerAfterErase["cells"]!!.jsonObject["1,1"] is kotlinx.serialization.json.JsonNull)
        assertTrue(layerAfterErase["edges"]!!.jsonObject["v:0:4"] is kotlinx.serialization.json.JsonNull)
        val grid = BoardMap.parseGrid(layerAfterErase)
        val rasterErased = BoardMap.rasterize(grid, layerAfterErase)
        assertNull("erased rule cell disappears", rasterErased.cells[BoardMap.Cell(1, 1)])
        assertNull("erased rule wall disappears", rasterErased.edges["v:0:4"])

        // clear:true deletes the sparse override key so the underlying rule returns
        call(
            d, BuiltinMapModule_CANVAS,
            """{"action":"paint","panelId":"map",
                "cells":[{"at":[1,1],"clear":true}],
                "edges":[{"between":[[3,0],[4,0]],"clear":true}]}""",
        )
        val layerAfterClear = mapNode(d, "map")["layers"]!!.jsonArray[0].jsonObject
        assertNull(layerAfterClear["cells"]!!.jsonObject["1,1"])
        assertNull(layerAfterClear["edges"]!!.jsonObject["v:0:4"])
        val rasterCleared = BoardMap.rasterize(grid, layerAfterClear)
        assertNotNull("cleared cell restores rule fill", rasterCleared.cells[BoardMap.Cell(1, 1)])
        assertNotNull("cleared edge restores rule wall", rasterCleared.edges["v:0:4"])
    }

    @Test
    fun `board_entity_upsert validates optional childMap`() = runBlocking {
        val d = draft()
        val ok1 = call(d, "board_entity_upsert", """{"entities":[{"id":"loc:hosp","name":"医院","kind":"location","childMap":"hosp_1f"}]}""")
        assertTrue(ok1, ok1.startsWith("已写入"))
        val ok2 = call(d, "board_entity_upsert", """{"entities":[{"id":"loc:dock","name":"码头","childMap":{"panelId":"map_harbor","layerId":"L1"}}]}""")
        assertTrue(ok2, ok2.startsWith("已写入"))
        val bad1 = call(d, "board_entity_upsert", """{"entities":[{"id":"loc:bad","name":"Bad","childMap":"../evil"}]}""")
        assertTrue(bad1, bad1.startsWith("未应用"))
        val bad2 = call(d, "board_entity_upsert", """{"entities":[{"id":"loc:bad2","name":"Bad2","childMap":{}}]}""")
        assertTrue(bad2, bad2.startsWith("未应用"))
    }

    private companion object {
        const val BuiltinMapModule_CANVAS = "board_map_canvas"
        const val BuiltinMapModule_UNITS = "board_map_units"
        const val BuiltinMapModule_QUERY = "board_map_query"
    }
}

private val zhTexts = PromptTexts.of(PromptRegistry.data.builtins.getValue(PromptRegistry.ORIGINAL_ZH), PromptRegistry.data, "user")
