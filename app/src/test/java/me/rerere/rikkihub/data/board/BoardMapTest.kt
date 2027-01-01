package me.rerere.rikkihub.data.board

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkihub.data.board.BoardMap.Cell
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.repository.BoardView
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

class BoardMapTest {
    private fun goldenRoot(): JsonObject {
        val file = listOf("src/test/resources/board/map-geometry-golden.json", "app/src/test/resources/board/map-geometry-golden.json")
            .map(::File).first { it.isFile }
        return JsonInstant.parseToJsonElement(file.readText()).jsonObject
    }

    private fun golden(): JsonArray = goldenRoot()["cases"]!!.jsonArray

    private fun obj(json: String) = JsonInstant.parseToJsonElement(json).jsonObject

    private fun cellOf(el: kotlinx.serialization.json.JsonElement) = el.jsonArray.let { Cell(it[0].jsonPrimitive.int, it[1].jsonPrimitive.int) }

    @Test
    fun `geometry matches the shared golden fixture`() {
        val failures = mutableListOf<String>()
        for (case in golden().map { it.jsonObject }) {
            val name = case["name"]!!.jsonPrimitive.content
            val grid = BoardMap.parseGrid(case["layer"]!!.jsonObject)
            case["axial"]?.jsonArray?.forEach { row ->
                val v = row.jsonArray.map { it.jsonPrimitive.int }
                val got = BoardMap.toAxial(grid, v[0], v[1])
                if (got != (v[2] to v[3])) failures += "$name axial(${v[0]},${v[1]}) = $got, want (${v[2]},${v[3]})"
                val back = BoardMap.fromAxial(grid, v[2], v[3])
                if (back != Cell(v[0], v[1])) failures += "$name fromAxial(${v[2]},${v[3]}) = $back"
            }
            case["centers"]!!.jsonArray.forEach { row ->
                val v = row.jsonArray.map { it.jsonPrimitive.content.toDouble() }
                val (x, y) = BoardMap.cellCenter(grid, Cell(v[0].toInt(), v[1].toInt()))
                if (abs(x - v[2]) > 1e-3 || abs(y - v[3]) > 1e-3) failures += "$name center(${v[0]},${v[1]}) = ($x,$y), want (${v[2]},${v[3]})"
            }
            case["neighbors"]!!.jsonArray.forEach { row ->
                val arr = row.jsonArray
                val cell = Cell(arr[0].jsonPrimitive.int, arr[1].jsonPrimitive.int)
                val want = arr[2].jsonArray.map(::cellOf)
                val got = BoardMap.neighbors(grid, cell)
                if (got != want) failures += "$name neighbors($cell) = $got, want $want"
            }
            case["edgeKeys"]!!.jsonArray.forEach { row ->
                val arr = row.jsonArray
                val want = (arr[2] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val got = BoardMap.edgeKey(grid, cellOf(arr[0]), cellOf(arr[1]))
                if (got != want) failures += "$name edgeKey(${arr[0]},${arr[1]}) = $got, want $want"
                if (got != null && BoardMap.normalizeEdgeKey(grid, got) != got) failures += "$name normalize($got) changed it"
            }
            case["regions"]!!.jsonArray.forEach { r ->
                val ro = r.jsonObject
                val cells = ro["cells"]!!.jsonArray.mapTo(linkedSetOf(), ::cellOf)
                val outer = ro["outerOnly"]!!.jsonPrimitive.content.toBoolean()
                val want = ro["expected"]!!.jsonArray.map { it.jsonPrimitive.content }
                val got = BoardMap.regionBorder(grid, cells, outer)
                if (got != want) failures += "$name regionBorder($cells, outer=$outer) = $got, want $want"
            }
            case["inversePoints"]?.jsonArray?.forEach { row ->
                val v = row.jsonArray
                val wx = v[0].jsonPrimitive.double
                val wy = v[1].jsonPrimitive.double
                val want = Cell(v[2].jsonPrimitive.int, v[3].jsonPrimitive.int)
                val got = BoardMap.pointToCell(grid, wx, wy)
                if (got != want) failures += "$name pointToCell($wx,$wy) = $got, want $want"
            }
        }
        val freeCases = goldenRoot()["freeCases"]!!.jsonObject
        freeCases["pointInPolygon"]!!.jsonArray.forEach { el ->
            val c = el.jsonObject
            val name = c["name"]!!.jsonPrimitive.content
            val poly = BoardMap.parsePoints(c["polygon"])
            c["queries"]!!.jsonArray.forEach { q ->
                val qa = q.jsonArray
                val x = qa[0].jsonPrimitive.double
                val y = qa[1].jsonPrimitive.double
                val want = qa[2].jsonPrimitive.boolean
                val got = BoardMap.pointInPolygon(poly, x, y)
                if (got != want) failures += "free.$name pointInPolygon($x,$y) = $got, want $want"
            }
        }
        freeCases["catmullRom"]!!.jsonArray.forEach { el ->
            val c = el.jsonObject
            val name = c["name"]!!.jsonPrimitive.content
            val pts = BoardMap.parsePoints(c["points"])
            val closed = c["closed"]!!.jsonPrimitive.boolean
            val steps = c["stepsPerSpan"]!!.jsonPrimitive.int
            val flat = BoardMap.catmullRomFlatten(pts, closed, steps)
            val wantCount = c["expectedCount"]!!.jsonPrimitive.int
            if (flat.size != wantCount) failures += "free.$name count=${flat.size}, want $wantCount"
            c["sampleIndices"]!!.jsonArray.forEach { s ->
                val sa = s.jsonArray
                val idx = sa[0].jsonPrimitive.int
                val wantPt = sa[1].jsonArray
                val (gx, gy) = flat[idx]
                val wx = wantPt[0].jsonPrimitive.double
                val wy = wantPt[1].jsonPrimitive.double
                if (abs(gx - wx) > 1e-3 || abs(gy - wy) > 1e-3) failures += "free.$name flat[$idx]=($gx,$gy), want ($wx,$wy)"
            }
        }
        freeCases["segmentIntersectsVector"]!!.jsonArray.forEach { el ->
            val c = el.jsonObject
            val name = c["name"]!!.jsonPrimitive.content
            val vec = c["vector"]!!.jsonObject
            c["segments"]!!.jsonArray.forEach { seg ->
                val sa = seg.jsonArray
                val p0 = BoardMap.parsePoint(sa[0])!!
                val p1 = BoardMap.parsePoint(sa[1])!!
                val want = sa[2].jsonPrimitive.boolean
                val got = BoardMap.segmentIntersectsVector(p0.first, p0.second, p1.first, p1.second, vec)
                if (got != want) failures += "free.$name segment($p0->$p1) = $got, want $want"
            }
        }
        val freeGrid = BoardMap.parseGrid(obj("""{"grid":{"type":"free"},"worldBounds":{"width":400,"height":400}}"""))
        freeCases["zoneInteriorPoints"]!!.jsonArray.forEach { el ->
            val c = el.jsonObject
            val name = c["name"]!!.jsonPrimitive.content
            val zone = c["zone"]!!.jsonObject
            val pt = BoardMap.zoneInteriorPoint(zone, freeGrid)
            if (pt == null || !BoardMap.pointInFreeZone(zone, pt.first, pt.second)) {
                failures += "free.$name zoneInteriorPoint=$pt not inside zone"
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun `edge references resolve from between and cell_edge`() {
        val square = BoardMap.parseGrid(obj("""{"cols":4,"rows":3}"""))
        assertEquals("v:1:2", BoardMap.resolveEdgeRef(square, obj("""{"between":[[1,1],[2,1]]}""")))
        assertEquals("h:0:3", BoardMap.resolveEdgeRef(square, obj("""{"cell_edge":{"cell":[3,0],"side":"n"}}""")))
        assertEquals("h:3:0", BoardMap.resolveEdgeRef(square, JsonPrimitive("h:3:0")))
        assertNull(BoardMap.resolveEdgeRef(square, JsonPrimitive("h:4:0")))
        assertNull(BoardMap.resolveEdgeRef(square, obj("""{"between":[[0,0],[1,1]]}""")))

        val pointy = BoardMap.parseGrid(obj("""{"cols":5,"rows":5,"grid":{"type":"hex"}}"""))
        // Odd row 1 of odd-r: east neighbour of (1,1) is (2,1), south-east is (2,2).
        assertEquals("he:1,1|2,1", BoardMap.resolveEdgeRef(pointy, obj("""{"cell_edge":{"cell":[1,1],"side":"E"}}""")))
        assertEquals("he:1,1|2,2", BoardMap.resolveEdgeRef(pointy, obj("""{"cell_edge":{"cell":[1,1],"side":"SE"}}""")))
        assertEquals("he:1,1|2,2", BoardMap.normalizeEdgeKey(pointy, "he:2,2|1,1"))
        assertNull(BoardMap.normalizeEdgeKey(pointy, "he:0,0|2,0"))
        val flat = BoardMap.parseGrid(obj("""{"cols":5,"rows":5,"grid":{"type":"hex","hexOrientation":"flat"}}"""))
        assertEquals("he:2,2|2,3", BoardMap.resolveEdgeRef(flat, obj("""{"cell_edge":{"cell":[2,2],"side":"S"}}""")))
    }

    @Test
    fun `rasterize applies rules in order and sparse overrides last`() {
        val layer = obj(
            """{"cols":6,"rows":4,"rules":[
              {"op":"rect_fill","from":[0,0],"to":[5,3],"fill":"surface-low","pattern":"tile"},
              {"op":"rect_fill","from":[0,0],"to":[2,1],"fill":"accent-soft"},
              {"op":"rect_border","from":[0,0],"to":[2,1],"preset":"wall","openings":[{"between":[[2,1],[3,1]],"preset":"door_open"}]},
              {"op":"edge_clear_rect","from":[3,0],"to":[5,3]},
              {"op":"edge_line","from":[0,3],"to":[2,3],"preset":"fence"},
              {"op":"cells_clear","cells":[[5,3]]},
              {"op":"rect_fill","from":[9,9],"to":[12,12],"fill":"ok-soft"},
              {"op":"spray"}
            ],
            "cells":{"1,1":{"tag":"桌"},"0,0":null,"7,0":{"fill":"x"}},
            "edges":{"v:0:3":{"preset":"door_locked"},"bad":{"preset":"wall"}}}""",
        )
        val grid = BoardMap.parseGrid(layer)
        val raster = BoardMap.rasterize(grid, layer)
        assertEquals("accent-soft", (raster.cells[Cell(1, 1)]!!["fill"] as JsonPrimitive).content)
        assertEquals("桌", (raster.cells[Cell(1, 1)]!!["tag"] as JsonPrimitive).content)
        assertNull("explicit null removes the rule fill", raster.cells[Cell(0, 0)])
        assertNull(raster.cells[Cell(5, 3)])
        assertEquals("tile", (raster.cells[Cell(4, 2)]!!["pattern"] as JsonPrimitive).content)
        assertEquals("wall", raster.edges["h:0:1"]!!.preset())
        assertEquals("door_open", raster.edges["v:1:3"]!!.preset())
        assertEquals("door_locked", raster.edges["v:0:3"]!!.preset())
        assertEquals("hidden", raster.edges["v:1:4"]!!.preset())
        assertEquals("fence", raster.edges["h:3:1"]!!.preset())
        assertTrue(raster.diagnostics.any { "spray" in it })
        assertTrue(raster.diagnostics.any { "7,0" in it })
        assertTrue(raster.diagnostics.any { "bad" in it })
        assertEquals("out-of-grid rule is clipped silently", 0, raster.cells.keys.count { it.c > 5 || it.r > 3 })
    }

    @Test
    fun `routes respect walls doors low walls and blocked cells`() {
        // Two rooms split by a wall on column line 3 with one door at row 1; a low wall inside the right room.
        fun layerWith(door: String, extra: String = "") = obj(
            """{"cols":6,"rows":3,"rules":[{"op":"edge_line","from":[3,0],"to":[3,3],"preset":"wall"}],
               "edges":{"v:1:3":{"preset":"$door"}$extra}}""",
        )
        fun route(layer: JsonObject, from: Cell, to: Cell): BoardMap.RouteResult {
            val grid = BoardMap.parseGrid(layer)
            return BoardMap.route(grid, BoardMap.rasterize(grid, layer), from, to)
        }
        val open = route(layerWith("door_open"), Cell(0, 1), Cell(5, 1)) as BoardMap.RouteResult.Found
        assertEquals(5, open.route.cost)
        assertEquals(0, open.route.closedDoors)
        val closed = route(layerWith("door_closed"), Cell(0, 1), Cell(5, 1)) as BoardMap.RouteResult.Found
        assertEquals(1, closed.route.closedDoors)
        assertEquals(BoardMap.RouteResult.Blocked(byLockedDoor = true), route(layerWith("door_locked"), Cell(0, 1), Cell(5, 1)))
        assertEquals(BoardMap.RouteResult.Blocked(byLockedDoor = false), route(layerWith("wall"), Cell(0, 1), Cell(5, 1)))
        val soft = route(layerWith("door_open", ""","v:0:5":{"preset":"wall_half"},"v:1:5":{"preset":"wall_half"},"v:2:5":{"preset":"wall_half"}"""), Cell(0, 1), Cell(5, 1)) as BoardMap.RouteResult.Found
        assertEquals(6, soft.route.cost)

        val blockedCell = obj("""{"cols":3,"rows":2,"cells":{"1,0":{"pattern":"crosshatch"},"1,1":{"passable":false}}}""")
        assertTrue(route(blockedCell, Cell(0, 0), Cell(2, 0)) is BoardMap.RouteResult.Blocked)

        val hex = obj("""{"cols":4,"rows":4,"grid":{"type":"hex"}}""")
        val hexRoute = route(hex, Cell(0, 0), Cell(3, 3)) as BoardMap.RouteResult.Found
        val hexGrid = BoardMap.parseGrid(hex)
        assertEquals(BoardMap.distance(hexGrid, Cell(0, 0), Cell(3, 3)), hexRoute.route.cost)
    }

    @Test
    fun `selections clip to the grid and disks use grid distance`() {
        val square = BoardMap.parseGrid(obj("""{"cols":5,"rows":5}"""))
        assertEquals(9, BoardMap.select(square, obj("""{"disk":{"center":[2,2],"radius":1}}"""))!!.size)
        assertEquals(4, BoardMap.select(square, obj("""{"disk":{"center":[0,0],"radius":1}}"""))!!.size)
        val hex = BoardMap.parseGrid(obj("""{"cols":7,"rows":7,"grid":{"type":"hex"}}"""))
        assertEquals(7, BoardMap.select(hex, obj("""{"disk":{"center":[3,3],"radius":1}}"""))!!.size)
        assertEquals(19, BoardMap.select(hex, obj("""{"disk":{"center":[3,3],"radius":2}}"""))!!.size)
        assertEquals(2, BoardMap.select(square, obj("""{"cells":[[0,0],[4,4],[5,5],[-1,0]]}"""))!!.size)
        assertNull(BoardMap.select(square, obj("""{"preset":"wall"}""")))
    }

    @Test
    fun `grid parsing clamps sizes and the cell budget`() {
        val big = BoardMap.parseGrid(obj("""{"cols":80,"rows":80,"grid":{"cellSize":200,"cellGap":-3}}"""))
        assertTrue(big.cellCount <= BoardMap.MAX_GRID_CELLS)
        assertEquals(96.0, big.cellSize, 0.0)
        assertEquals(0.0, big.gap, 0.0)
        val evenQ = BoardMap.parseGrid(obj("""{"grid":{"type":"hex","hexOrientation":"flat","hexOffset":"even-q"}}"""))
        assertTrue(evenQ.hex && !evenQ.pointy && !evenQ.odd)
        val mismatched = BoardMap.parseGrid(obj("""{"grid":{"type":"hex","hexOrientation":"flat","hexOffset":"even-r"}}"""))
        assertTrue("an offset of the other orientation falls back to odd", mismatched.odd)
    }

    @Test
    fun `coordinate labels use spreadsheet columns`() {
        assertEquals("A1", BoardMap.coordLabel(Cell(0, 0)))
        assertEquals("Z3", BoardMap.coordLabel(Cell(25, 2)))
        assertEquals("AA1", BoardMap.coordLabel(Cell(26, 0)))
        assertEquals("CB10", BoardMap.coordLabel(Cell(79, 9)))
    }

    @Test
    fun `hardened parsing avoids overflow on huge edge keys, edge_line and disk selections`() {
        val square = BoardMap.parseGrid(obj("""{"cols":6,"rows":4}"""))
        val hex = BoardMap.parseGrid(obj("""{"cols":6,"rows":4,"grid":{"type":"hex"}}"""))
        assertNull(BoardMap.normalizeEdgeKey(square, "h:99999999999999999999:0"))
        assertNull(BoardMap.normalizeEdgeKey(square, "v:0:-99999999999999999999"))
        assertNull(BoardMap.normalizeEdgeKey(hex, "he:999999999999999999,0|1,0"))
        assertNull(BoardMap.edgeCells(square, "h:99999999999999999999:0"))
        assertNull(BoardMap.edgeCells(hex, "he:0,0|999999999999999999,1"))

        val hugeLine = obj(
            """{"cols":6,"rows":4,"rules":[
              {"op":"edge_line","from":[-1000000000,2],"to":[1000000000,2],"preset":"wall"},
              {"op":"edge_line","from":[3,-1000000000],"to":[3,1000000000],"preset":"fence"},
              {"op":"cells_fill","disk":{"center":[2147483647,0],"radius":5},"fill":"ok-soft"}
            ]}""",
        )
        val raster = BoardMap.rasterize(square, hugeLine)
        assertEquals("wall", raster.edges["h:2:0"]!!.preset())
        assertEquals("wall", raster.edges["h:2:5"]!!.preset())
        assertEquals("fence", raster.edges["v:0:3"]!!.preset())
        assertEquals("fence", raster.edges["v:3:3"]!!.preset())
        assertEquals(10, raster.edges.size)
        assertTrue(raster.cells.isEmpty())
    }

    @Test
    fun `walkV2Maps and replaceV2MapAt match board js exact paths across containers`() {
        val m1 = obj("""{"type":"map","version":2,"layers":[{"id":"a","cols":4,"rows":4}]}""")
        val m2 = obj("""{"type":"map","version":2,"layers":[{"id":"b","cols":5,"rows":5}]}""")
        val m3 = obj("""{"type":"map","version":2,"layers":[{"id":"c","cols":6,"rows":6}]}""")
        val m4 = obj("""{"type":"map","version":2,"layers":[{"id":"d","cols":7,"rows":7}]}""")
        val tree = obj(
            """{
              "type":"column",
              "children":[
                {"type":"collapse","title":"Fold","children":[$m1]},
                {"type":"tabs","tabs":[
                  {"id":"t0","children":[$m2]},
                  {"id":"t1","content":$m3}
                ]},
                {"type":"list","item":$m4}
              ]
            }""",
        )
        val found = BoardMap.walkV2Maps(tree, prefix = "r")
        assertEquals(listOf("r.0.c.0", "r.1.t0.0", "r.1.t1.content", "r.2.item"), found.map { it.nodePath })

        val replaced = obj("""{"type":"map","version":2,"terrainLocked":true,"layers":[{"id":"c2","cols":6,"rows":6}]}""")
        val nextTree = BoardMap.replaceV2MapAt(tree, "r.1.t1.content", replaced, prefix = "r")!!
        val after = BoardMap.walkV2Maps(nextTree, prefix = "r").associateBy { it.nodePath }
        assertTrue(BoardMap.isTerrainLocked(after["r.1.t1.content"]!!.node))
        assertFalse(BoardMap.isTerrainLocked(after["r.0.c.0"]!!.node))
        assertFalse(BoardMap.isTerrainLocked(after["r.1.t0.0"]!!.node))
        assertNull(BoardMap.replaceV2MapAt(tree, "r.99.missing", replaced, prefix = "r"))
    }

    @Test
    fun `patchAtPath preserves JsonArray ancestors and combines multiple array updates safely`() {
        val root = obj("""{"scenes":[{"markers":[{"id":"a"}],"paths":[{"id":"p1"}],"current":"a"},{"markers":[{"id":"b"}]}]}""")
        val combined = BoardMap.patchAtPaths(
            root,
            listOf(
                listOf("scenes", "0", "markers") to JsonArray(emptyList()),
                listOf("scenes", "0", "current") to kotlinx.serialization.json.JsonNull,
            ),
        )
        val merged = root.mergePatch(combined)
        val scenes = merged["scenes"]!!.jsonArray
        assertEquals(2, scenes.size)
        assertTrue(scenes[0].jsonObject["markers"]!!.jsonArray.isEmpty())
        assertNull(scenes[0].jsonObject["current"])
        assertEquals(1, scenes[0].jsonObject["paths"]!!.jsonArray.size)
        assertEquals("b", scenes[1].jsonObject["markers"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content)

        assertThrows(BoardOpException::class.java) {
            BoardMap.patchAtPath(root, listOf("scenes", "9", "markers"), JsonArray(emptyList()))
        }
        assertThrows(BoardOpException::class.java) {
            BoardMap.patchAtPath(root, listOf("scenes", "notAnIndex", "markers"), JsonArray(emptyList()))
        }
    }

    @Test
    fun `compiled grid fog matches isCellRevealed across 60x60 grid for defaultHidden true and false`() {
        val grid = BoardMap.parseGrid(obj("""{"cols":60,"rows":60}"""))
        val rects = (0 until 120).map { i ->
            val c0 = (i * 7) % 55
            val r0 = (i * 11) % 55
            val c1 = (c0 + 2 + (i % 4)).coerceAtMost(59)
            val r1 = (r0 + 2 + (i % 3)).coerceAtMost(59)
            // Mix inverted from/to coordinates to test min/max normalization too.
            val (fc, fr, tc, tr) = if (i % 2 == 0) listOf(c0, r0, c1, r1) else listOf(c1, r1, c0, r0)
            JsonObject(
                mapOf(
                    "from" to JsonArray(listOf(JsonPrimitive(fc), JsonPrimitive(fr))),
                    "to" to JsonArray(listOf(JsonPrimitive(tc), JsonPrimitive(tr))),
                ),
            )
        }
        val cells = (0 until 400).map { i ->
            JsonArray(listOf(JsonPrimitive((i * 13) % 60), JsonPrimitive((i * 17) % 60)))
        }

        for (defaultHidden in listOf(true, false)) {
            val rectKey = if (defaultHidden) "revealedRects" else "hiddenRects"
            val cellKey = if (defaultHidden) "revealedCells" else "hiddenCells"
            val fog = JsonObject(
                mapOf(
                    "enabled" to JsonPrimitive(true),
                    "defaultHidden" to JsonPrimitive(defaultHidden),
                    rectKey to JsonArray(rects),
                    cellKey to JsonArray(cells),
                ),
            )
            val compiled = BoardMap.CompiledGridFog.compile(fog)
            var revealedCount = 0
            for (r in 0 until 60) {
                for (c in 0 until 60) {
                    val cell = Cell(c, r)
                    val expected = BoardMap.isCellRevealed(grid, fog, cell)
                    val actual = compiled.isRevealed(cell)
                    assertEquals("mismatch at ($c,$r) defaultHidden=$defaultHidden", expected, actual)
                    if (actual) revealedCount++
                }
            }

            // Full viewer projection over 60x60 grid should match revealedCount and stay fast.
            val panelJson = JsonInstant.encodeToString(
                JsonObject.serializer(),
                JsonObject(
                    mapOf(
                        "type" to JsonPrimitive("map"),
                        "version" to JsonPrimitive(2),
                        "layers" to JsonArray(
                            listOf(
                                JsonObject(
                                    mapOf(
                                        "id" to JsonPrimitive("L1"),
                                        "cols" to JsonPrimitive(60),
                                        "rows" to JsonPrimitive(60),
                                        "rules" to JsonArray(
                                            listOf(
                                                obj("""{"op":"rect_fill","from":[0,0],"to":[59,59],"fill":"surface-low"}"""),
                                            ),
                                        ),
                                        "fog" to fog,
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            )
            val startNanos = System.nanoTime()
            val projected = JsonInstant.parseToJsonElement(
                BoardMap.projectMapForViewer(panelJson, revealHidden = false),
            ).jsonObject
            val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
            val visibleCells = projected["layers"]!!.jsonArray[0].jsonObject["cells"]!!.jsonObject
            assertEquals("projected cell count defaultHidden=$defaultHidden", revealedCount, visibleCells.size)
            assertTrue("60x60 grid fog projection took ${elapsedMs}ms", elapsedMs < 3_000L)
        }

        // Disabled & null fog reveal everything
        val disabled = BoardMap.CompiledGridFog.compile(obj("""{"enabled":false,"defaultHidden":true}"""))
        assertTrue(disabled.isRevealed(Cell(0, 0)))
        assertTrue(BoardMap.CompiledGridFog.compile(null).isRevealed(Cell(59, 59)))
    }

    @Test
    fun `free canvas bezier and vector fog projection stays equivalent and fast at scale`() {
        val vectors = mutableListOf<JsonObject>()
        // Giant closed bezier enclosing a small reveal circle at (100, 100)
        vectors += obj(
            """{"id":"bz_enclosing","kind":"bezier","closed":true,"points":[[20,20],[220,20],[220,220],[20,220]]}""",
        )
        // Open bezier passing directly through (100, 100)
        vectors += obj(
            """{"id":"bz_open_hit","kind":"bezier","closed":false,"strokeWidth":6,"points":[[10,100],[60,100],[140,100],[200,100]]}""",
        )
        // Open bezier far away in fog
        vectors += obj(
            """{"id":"bz_open_hidden","kind":"bezier","closed":false,"strokeWidth":4,"points":[[600,600],[700,620],[800,600],[900,640]]}""",
        )
        // Closed bezier far away in fog
        vectors += obj(
            """{"id":"bz_closed_hidden","kind":"bezier","closed":true,"points":[[650,100],[750,100],[750,200],[650,200]]}""",
        )
        // 56 extra complex multi-point beziers in hidden region for stress timing
        for (i in 0 until 56) {
            val ox = 520.0 + (i % 8) * 55.0
            val oy = 320.0 + (i / 8) * 80.0
            vectors += obj(
                """{"id":"bz_bulk_$i","kind":"bezier","closed":${i % 2 == 0},"points":[[$ox,$oy],[${ox + 15},${oy + 20}],[${ox + 30},$oy],[${ox + 45},${oy + 25}],[${ox + 35},${oy + 45}],[${ox + 10},${oy + 40}]]}""",
            )
        }
        val fogShapes = mutableListOf<JsonObject>()
        fogShapes += obj("""{"op":"reveal","kind":"circle","center":[100,100],"radius":24}""")
        // Add 39 cover/reveal shapes elsewhere to stress anchor + shape evaluation
        for (i in 0 until 39) {
            val cx = 300.0 + (i % 5) * 30.0
            val cy = 50.0 + (i / 5) * 30.0
            fogShapes += obj("""{"op":"cover","kind":"circle","center":[$cx,$cy],"radius":10}""")
        }

        val panelJson = JsonInstant.encodeToString(
            JsonObject.serializer(),
            JsonObject(
                mapOf(
                    "type" to JsonPrimitive("map"),
                    "version" to JsonPrimitive(2),
                    "layers" to JsonArray(
                        listOf(
                            JsonObject(
                                mapOf(
                                    "id" to JsonPrimitive("free1"),
                                    "grid" to obj("""{"type":"free","cellSize":24}"""),
                                    "worldBounds" to obj("""{"width":1000,"height":1000}"""),
                                    "vectors" to JsonArray(vectors),
                                    "fog" to JsonObject(
                                        mapOf(
                                            "enabled" to JsonPrimitive(true),
                                            "defaultHidden" to JsonPrimitive(true),
                                            "shapes" to JsonArray(fogShapes),
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )

        val startNanos = System.nanoTime()
        val projected = JsonInstant.parseToJsonElement(
            BoardMap.projectMapForViewer(panelJson, revealHidden = false),
        ).jsonObject
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L

        val keptIds = projected["layers"]!!.jsonArray[0].jsonObject["vectors"]!!.jsonArray
            .map { it.jsonObject["id"]!!.jsonPrimitive.content }
            .toSet()
        assertEquals(setOf("bz_enclosing", "bz_open_hit"), keptIds)
        assertTrue("free canvas 60-bezier fog projection took ${elapsedMs}ms", elapsedMs < 3_000L)
    }

    @Test
    fun `boardPayload and collectLiveReachableAssetNames share projection semantics consistently`() {
        val mapJson = """{
          "type":"map","version":2,
          "layers":[
            {"id":"vis","cols":4,"rows":4,"bgImage":"asset:visible_map.png",
             "fog":{"enabled":true,"defaultHidden":true,"revealedRects":[{"from":[0,0],"to":[1,1]}]}},
            {"id":"hid","cols":4,"rows":4,"bgImage":"asset:fogged_map.png",
             "fog":{"enabled":true,"defaultHidden":true,"revealedRects":[]}}
          ]
        }"""
        val freeHtml = """<img src="asset:free_only.png"><img src="asset:secret_only.png">"""
        val state = obj(
            """{
              "_entities":{
                "pub":{"id":"pub","avatar":"asset:pub_avatar.png"},
                "sec":{"id":"sec","hiddenEntity":true,"avatar":"asset:secret_only.png"}
              }
            }""",
        )
        val edit = BoardSnapshot().apply(
            listOf(
                BoardOp.PanelAdd("m1", "Map", BoardPanelType.COMPONENT, mapJson, null, null, false, false, false, false),
                BoardOp.PanelAdd("f1", "Free", BoardPanelType.FREE, freeHtml, null, null, false, false, false, false),
                BoardOp.StateSet(state),
            ),
        ) { error("unused") }
        val view = BoardView(
            board = BoardEntity(
                id = "b1",
                name = "Test",
                kind = BoardKind.CONVERSATION.name,
                createdAt = 1L,
                updatedAt = 1L,
            ),
            settings = BoardSettings(revealHidden = false),
            layout = BoardLayout(),
            revision = null,
            snapshot = edit.snapshot,
            blobs = edit.newBlobs,
            updatedElsewhere = false,
        )

        val payload1 = boardPayload(view, BoardMode.FOCUS, emptyMap(), emptyMap())
        val payload2 = boardPayload(view, BoardMode.TRAY, emptyMap(), emptyMap())
        assertEquals(payload1["state"], payload2["state"])
        assertEquals(payload1["panels"], payload2["panels"])

        val reachable1 = collectLiveReachableAssetNames(view.snapshot, view.blobs, revealHidden = false)
        val reachable2 = collectLiveReachableAssetNames(view.snapshot, view.blobs, revealHidden = false)
        assertEquals(reachable1, reachable2)
        assertEquals(setOf("visible_map.png", "pub_avatar.png", "free_only.png"), reachable1)

        val gmReachable = collectLiveReachableAssetNames(view.snapshot, view.blobs, revealHidden = true)
        assertTrue("fogged_map.png" in gmReachable)
        assertTrue("secret_only.png" in gmReachable)
    }

    private fun JsonObject.preset() = (this["preset"] as JsonPrimitive).content
}
