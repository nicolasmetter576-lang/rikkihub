package me.rerere.rikkihub.data.board

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.board.BoardMap.Cell
import me.rerere.rikkihub.data.db.dao.BoardDAO
import me.rerere.rikkihub.data.db.dao.BoardRevisionRefRow
import me.rerere.rikkihub.data.db.entity.BoardAssistantBindingEntity
import me.rerere.rikkihub.data.db.entity.BoardBlobEntity
import me.rerere.rikkihub.data.db.entity.BoardConversationBindingEntity
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.db.entity.BoardRevisionEntity
import me.rerere.rikkihub.data.db.entity.BoardSessionEntity
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.toSnapshot
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * JVM tests for board map behavior:
 * fog projection & state filter, forced FULL baseline on GM-off / fog-shrink, spatial digest fog & free canvas,
 * terrainLocked zero-bypass, branch write-lock stale-base guard, explicit orphan `_map_units` cleanup,
 * host-side editor save compiler, runtime version 2/3 pack codec, and free canvas / fog tools.
 */
class BoardMapPhase3Test {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun obj(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

    private suspend fun call(draft: BoardAgent.Draft, name: String, args: String): String {
        val tool = draft.tools.first { it.name == name }
        return tool.execute(Json.parseToJsonElement(args)).filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    }

    private fun draft(
        base: BoardSnapshot = BoardSnapshot(),
        blobs: Map<String, String> = emptyMap(),
        catalog: BoardPresetCatalog = BoardPresetCatalog(),
    ) = BoardAgent.Draft(base = base, blobs = blobs, catalog = catalog, modules = BoardModules.BUILTIN)

    private fun blobsOf(d: BoardAgent.Draft): Map<String, String> =
        d.currentSnapshot().panels.flatMap { listOfNotNull(it.contentHash, it.dockHash) }
            .distinct()
            .mapNotNull { h -> d.readBlob(h)?.let { h to it } }
            .toMap()

    private fun makeRevision(id: String, snapshot: BoardSnapshot, parentId: String? = null, createdAt: Long = 1L): BoardRevisionEntity =
        BoardRevisionEntity(
            id = id,
            boardId = "b1",
            parentRevisionId = parentId,
            conversationId = "c1",
            anchorMessageId = "m1",
            source = BoardRevisionSource.AGENT.name,
            panels = JsonInstant.encodeToString(ListSerializer(BoardPanel.serializer()), snapshot.panels),
            state = JsonInstant.encodeToString(JsonObject.serializer(), snapshot.state),
            theme = JsonInstant.encodeToString(JsonObject.serializer(), snapshot.theme),
            note = "",
            createdAt = createdAt,
        )

    // ==================== 10-1: Viewer Projection (Fog) ====================

    private suspend fun commitAgent(repo: BoardRepository, boardId: String, baseRevisionId: String, ops: List<BoardOp>) =
        (BoardWorker.commitOps(
            repo,
            BoardWorker.Job(
                runId = "run",
                conversationId = "conv-1",
                assistantId = kotlin.uuid.Uuid.random(),
                boardId = boardId,
                pathMessageIds = listOf("m1"),
                baseRevisionId = baseRevisionId,
                task = "",
                withdrawn = { false },
            ),
            ops,
        ) as WorkerCommit.Committed).revision

    @Test
    fun `10-1 projectMapForViewer strips unrevealed grid terrain, zones, interior edges and 0pct bgImage`() {
        val panelJson = """{
          "type":"map","version":2,
          "layers":[{
            "id":"1F","cols":6,"rows":4,"bgImage":"asset:floor.webp",
            "rules":[
              {"op":"rect_fill","from":[0,0],"to":[5,3],"fill":"surface-low"},
              {"op":"edge_line","from":[2,0],"to":[2,4],"preset":"wall"},
              {"op":"edge_line","from":[4,0],"to":[4,4],"preset":"door_locked"}
            ],
            "zones":[
              {"id":"entry","label":"入口","from":[0,0],"to":[2,3]},
              {"id":"secret","label":"密室","from":[4,0],"to":[5,3]}
            ],
            "fog":{"enabled":true,"defaultHidden":true,"revealedRects":[{"from":[0,0],"to":[1,1]}]}
          }]
        }"""

        // GM view keeps raw panel untouched
        assertEquals(panelJson, BoardMap.projectMapForViewer(panelJson, revealHidden = true))

        // Player view strips rules, unrevealed cells, interior secret edges, and 0%-revealed secret room
        val projected = Json.parseToJsonElement(BoardMap.projectMapForViewer(panelJson, revealHidden = false)).jsonObject
        val layer = projected["layers"]!!.jsonArray[0].jsonObject
        assertTrue("rules stripped in player view", layer["rules"]!!.jsonArray.isEmpty())
        val cells = layer["cells"]!!.jsonObject
        assertEquals(setOf("0,0", "1,0", "0,1", "1,1"), cells.keys)
        val edges = layer["edges"]!!.jsonObject
        assertNotNull("frontier wall adjacent to revealed [1,0] is kept", edges["v:0:2"])
        assertNotNull("frontier wall adjacent to revealed [1,1] is kept", edges["v:1:2"])
        assertNull("unrevealed wall at [1,3]|[2,3] is stripped", edges["v:3:2"])
        assertNull("unrevealed locked door at col 4 is stripped", edges["v:0:4"])
        val zones = layer["zones"]!!.jsonArray.map { it.jsonObject }
        assertEquals("0%-revealed secret zone dropped", listOf("entry"), zones.map { it["id"]!!.jsonPrimitive.content })
        assertNull("zone bounds stripped so unrevealed range isn't leaked", zones[0]["from"])
        assertEquals(4, zones[0]["cells"]!!.jsonArray.size)
        assertEquals("asset:floor.webp", layer["bgImage"]!!.jsonPrimitive.content)

        // 0% revealed removes bgImage too
        val allHidden = panelJson.replace("""[{"from":[0,0],"to":[1,1]}]""", "[]")
        val projectedZero = Json.parseToJsonElement(BoardMap.projectMapForViewer(allHidden, revealHidden = false)).jsonObject
        val zeroLayer = projectedZero["layers"]!!.jsonArray[0].jsonObject
        assertNull("0%-revealed layer strips bgImage", zeroLayer["bgImage"])
        assertTrue(zeroLayer["cells"]!!.jsonObject.isEmpty())
        assertTrue(zeroLayer["zones"]!!.jsonArray.isEmpty())
    }

    @Test
    fun `10-1 projectMapForViewer drops 0pct revealed free vectors and zones while keeping large shapes containing reveal holes`() {
        val freePanel = """{
          "type":"map","version":2,
          "layers":[{
            "id":"coast","grid":{"type":"free","cellSize":24},"worldBounds":{"width":480,"height":320},"bgImage":"asset:sea.webp",
            "vectors":[
              {"id":"v_giant_floor","kind":"polygon","points":[[0,0],[480,0],[480,320],[0,320]],"fill":"surface-low"},
              {"id":"v_visible_rock","kind":"ellipse","center":[100,100],"rx":20,"ry":20,"passable":"blocked"},
              {"id":"v_hidden_vault","kind":"rect","x":380,"y":240,"width":60,"height":50,"fill":"danger-soft"}
            ],
            "zones":[
              {"id":"z_beach","label":"沙滩","circle":{"center":[100,100],"radius":60}},
              {"id":"z_cave","label":"隐藏洞窟","rect":{"x":380,"y":240,"width":80,"height":60}}
            ],
            "fog":{"enabled":true,"defaultHidden":true,"shapes":[{"op":"reveal","kind":"circle","center":[100,100],"radius":40}]}
          }]
        }"""

        val proj = Json.parseToJsonElement(BoardMap.projectMapForViewer(freePanel, revealHidden = false)).jsonObject
        val layer = proj["layers"]!!.jsonArray[0].jsonObject
        val vecIds = layer["vectors"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertTrue("large polygon containing reveal hole stays visible", "v_giant_floor" in vecIds)
        assertTrue("vector inside reveal circle stays visible", "v_visible_rock" in vecIds)
        assertFalse("0%-revealed vault vector is dropped", "v_hidden_vault" in vecIds)
        val zoneIds = layer["zones"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertEquals(listOf("z_beach"), zoneIds)
        assertEquals("asset:sea.webp", layer["bgImage"]!!.jsonPrimitive.content)

        // 0% revealed free layer drops bgImage and all vectors/zones
        val zeroFree = freePanel.replace("""[{"op":"reveal","kind":"circle","center":[100,100],"radius":40}]""", "[]")
        val projZero = Json.parseToJsonElement(BoardMap.projectMapForViewer(zeroFree, revealHidden = false)).jsonObject
        val zeroLayer = projZero["layers"]!!.jsonArray[0].jsonObject
        assertNull(zeroLayer["bgImage"])
        assertTrue(zeroLayer["vectors"]!!.jsonArray.isEmpty())
        assertTrue(zeroLayer["zones"]!!.jsonArray.isEmpty())
    }

    // ==================== 10-2: BoardRecord Forced FULL on GM-off & Fog Shrink ====================

    @Test
    fun `10-3 and 10-10 fogFilterState scopes omissions per path, intersects shared stores, filters custom binds and fogged path via`() {
        val map1Json = """{
          "type":"map","version":2,
          "layers":[{
            "id":"L1","cols":6,"rows":4,
            "fog":{"enabled":true,"defaultHidden":true,"revealedRects":[{"from":[0,0],"to":[1,3]},{"from":[4,0],"to":[5,3]}]}
          }]
        }"""
        val map2Json = """{"type":"map","version":2,"layers":[{"id":"L1","cols":6,"rows":4}]}"""
        val sharedAJson = """{
          "type":"map","version":2,"markersBind":"shared.units","pathsBind":"shared.paths","currentBind":"shared.cur",
          "layers":[{"id":"L1","cols":6,"rows":4,"fog":{"enabled":true,"defaultHidden":true,"revealedRects":[{"from":[0,0],"to":[1,1]}]}}]
        }"""
        val sharedBJson = """{
          "type":"map","version":2,"markersBind":"shared.units","pathsBind":"shared.paths","currentBind":"shared.cur",
          "layers":[{"id":"L1","cols":6,"rows":4}]
        }"""
        val customJson = """{
          "type":"map","version":2,"markersBind":"scene.custom_actors","pathsBind":"scene.custom_links","currentBind":"scene.focus",
          "layers":[{"id":"L1","cols":6,"rows":4}]
        }"""

        val rawState = obj(
            """{
              "_entities":{"ent_secret":{"id":"ent_secret","name":"幕后黑手","hiddenEntity":true},"ent_pub":{"id":"ent_pub","name":"路人"}},
              "_map_units":{
                "map1":{
                  "current":"u1",
                  "markers":[
                    {"id":"u1","col":2,"row":1,"label":"雾中人"},
                    {"id":"a","col":0,"row":1,"label":"左端"},
                    {"id":"b","col":5,"row":1,"label":"右端"},
                    {"id":"c","col":1,"row":2,"label":"左邻"}
                  ],
                  "paths":[
                    {"id":"p_fog_end","from":"a","to":"u1"},
                    {"id":"p_cross_fog","from":"a","to":"b"},
                    {"id":"p_via_fog","from":"a","to":"c","via":[[3,1]]},
                    {"id":"p_safe","from":"a","to":"c"}
                  ]
                },
                "map2":{
                  "current":"u1",
                  "markers":[{"id":"u1","col":2,"row":1,"label":"明处同名"},{"id":"u2","col":3,"row":1,"label":"同伴"}],
                  "paths":[{"id":"p_m2","from":"u1","to":"u2"}]
                }
              },
              "shared":{
                "cur":"s2",
                "units":[{"id":"s1","col":0,"row":0,"label":"可见"},{"id":"s2","col":4,"row":3,"label":"被A雾遮"}],
                "paths":[{"id":"ps","from":"s1","to":"s2"}]
              },
              "scene":{
                "focus":"cu_hidden",
                "custom_actors":[
                  {"id":"cu_pub","col":0,"row":0,"entityId":"ent_pub"},
                  {"id":"cu_hidden","col":1,"row":1,"entityId":"ent_secret"}
                ],
                "custom_links":[{"id":"cl1","from":"cu_pub","to":"cu_hidden"}]
              }
            }""",
        )
        val edit = BoardSnapshot().apply(
            listOf(
                BoardOp.PanelAdd("map1", "M1", BoardPanelType.COMPONENT, map1Json, null, null, false, false, false, false),
                BoardOp.PanelAdd("map2", "M2", BoardPanelType.COMPONENT, map2Json, null, null, false, false, false, false),
                BoardOp.PanelAdd("shA", "SA", BoardPanelType.COMPONENT, sharedAJson, null, null, false, false, false, false),
                BoardOp.PanelAdd("shB", "SB", BoardPanelType.COMPONENT, sharedBJson, null, null, false, false, false, false),
                BoardOp.PanelAdd("cust", "C", BoardPanelType.COMPONENT, customJson, null, null, false, false, false, false),
                BoardOp.StateSet(rawState),
            ),
        ) { error("unused") }

        val stateFiltered = BoardStateFilter.filterForViewer(edit.snapshot.state, revealHidden = false)
        val finalState = BoardMap.fogFilterState(
            snapshot = edit.snapshot,
            blobs = edit.newBlobs,
            state = stateFiltered.state,
            revealHidden = false,
            omittedEntityIds = stateFiltered.omittedEntityIds,
        )

        // map1: u1 dropped, current cleared, paths crossing fog midpoint or via dropped, safe path kept
        val m1 = finalState["_map_units"]!!.jsonObject["map1"]!!.jsonObject
        assertEquals(listOf("a", "b", "c"), m1["markers"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertEquals(listOf("p_safe"), m1["paths"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertNull("fogged current cleared on map1", m1["current"])

        // map2: SAME id "u1" is NOT touched by map1's omission!
        val m2 = finalState["_map_units"]!!.jsonObject["map2"]!!.jsonObject
        assertEquals(listOf("u1", "u2"), m2["markers"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertEquals(listOf("p_m2"), m2["paths"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertEquals("u1", m2["current"]!!.jsonPrimitive.content)

        // sharedA + sharedB: intersection hides s2 (fogged by A even though B has no fog), drops path and clears cur
        val sh = finalState["shared"]!!.jsonObject
        assertEquals(listOf("s1"), sh["units"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertTrue(sh["paths"]!!.jsonArray.isEmpty())
        assertNull(sh["cur"])

        // custom_actors (non-standard array name): entity-linked hidden actor filtered & cascaded!
        val sc = finalState["scene"]!!.jsonObject
        assertEquals(listOf("cu_pub"), sc["custom_actors"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertTrue(sc["custom_links"]!!.jsonArray.isEmpty())
        assertNull(sc["focus"])
    }

    @Test
    fun `10-3 BoardStateFilter isolates hidden marker id collisions across two maps`() {
        val state = obj(
            """{
              "_map_units":{
                "map1":{"markers":[{"id":"u1","hidden":true},{"id":"u2"}],"paths":[{"id":"p1","from":"u1","to":"u2"}]},
                "map2":{"markers":[{"id":"u1","label":"Visible"},{"id":"u2"}],"paths":[{"id":"p2","from":"u1","to":"u2"}]}
              }
            }""",
        )
        val res = BoardStateFilter.filterForViewer(state, revealHidden = false)
        val m1 = res.state["_map_units"]!!.jsonObject["map1"]!!.jsonObject
        val m2 = res.state["_map_units"]!!.jsonObject["map2"]!!.jsonObject
        assertEquals(listOf("u2"), m1["markers"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertTrue(m1["paths"]!!.jsonArray.isEmpty())
        assertEquals(listOf("u1", "u2"), m2["markers"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertEquals(listOf("p2"), m2["paths"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
    }

    @Test
    fun `10-6 terrainLocked blocks all terrain bypasses including dock and preset rollback while allowing fog, layer_switch and units`() = runBlocking {
        val assetsRoot = File("src/main/assets").takeIf { it.isDirectory } ?: File("app/src/main/assets")
        val catalog = BoardPresetRegistry(FileBoardAssetSource(assetsRoot), tempFolder.newFolder("u-lock"), BoardModules.BUILTIN).ensureLoaded()

        val lockedMapJson = """{
          "type":"map","version":2,"terrainLocked":true,
          "layers":[
            {"id":"1F","label":"一层","cols":6,"rows":4,"rules":[{"op":"rect_fill","from":[0,0],"to":[5,3],"fill":"surface-low"}]},
            {"id":"2F","label":"二层","cols":6,"rows":4}
          ]
        }"""
        val lockedDockJson = """{"type":"map","version":2,"terrainLocked":true,"layers":[{"id":"mini","cols":4,"rows":4}]}"""
        val initEdit = BoardSnapshot().apply(
            listOf(
                BoardOp.PanelAdd("map", "地图", BoardPanelType.COMPONENT, lockedMapJson, null, null, false, false, false, false),
                BoardOp.PanelAdd("dockmap", "小地图", BoardPanelType.COMPONENT, """{"type":"text","text":"info"}""", lockedDockJson, null, true, false, false, false),
            ),
        ) { error("unused") }
        val d = draft(initEdit.snapshot, initEdit.newBlobs, catalog)

        // Summary advertises terrainLocked=true
        val summary = BoardPrompt.describeSummary(d.currentSnapshot(), blobsOf(d))
        assertTrue(summary, "id=\"map\"" in summary && "terrainLocked=true" in summary)

        // All terrain mutation tools rejected
        assertTrue(call(d, "board_map_canvas", """{"action":"paint","panelId":"map","cells":[{"at":[0,0],"fill":"ok-soft"}]}""").startsWith("未应用"))
        assertTrue(call(d, "board_map_canvas", """{"action":"grid","panelId":"map","cols":8,"rows":8}""").startsWith("未应用"))
        assertTrue(call(d, "board_map_canvas", """{"action":"layer_add","panelId":"map","layer":{"id":"3F","cols":4,"rows":4}}""").startsWith("未应用"))
        assertTrue(call(d, "board_map_canvas", """{"action":"layer_remove","panelId":"map","layerId":"2F"}""").startsWith("未应用"))
        assertTrue(call(d, "board_map_canvas", """{"action":"init","panelId":"map","layers":[{"id":"1F","cols":4,"rows":4}]}""").startsWith("未应用"))

        // Low-level board_apply bypasses rejected: PanelRemove, PanelReplace, PanelSet(type=FREE), unlock, wrapping in if=false
        assertTrue(call(d, "board_apply", """{"ops":[{"op":"panel.remove","id":"map"}]}""").startsWith("未应用"))
        assertTrue(call(d, "board_apply", """{"ops":[{"op":"panel.replace","id":"map","old":"surface-low","new":"ok-soft"}]}""").startsWith("未应用"))
        assertTrue(call(d, "board_apply", """{"ops":[{"op":"panel.set","id":"map","type":"free"}]}""").startsWith("未应用"))
        assertTrue(call(d, "board_apply", """{"ops":[{"op":"panel.set","id":"map","content":${JsonPrimitive(lockedMapJson.replace("\"terrainLocked\":true", "\"terrainLocked\":false"))}}]}""").startsWith("未应用"))
        assertTrue(call(d, "board_apply", """{"ops":[{"op":"panel.set","id":"map","content":{"type":"column","if":false,"children":[$lockedMapJson]}}]}""").startsWith("未应用"))

        // Dock-embedded terrainLocked map protected too (clearing dock / replacing dock / changing dock terrain)
        assertTrue(call(d, "board_apply", """{"ops":[{"op":"panel.set","id":"dockmap","dock":""}]}""").startsWith("未应用"))
        assertTrue(call(d, "board_apply", """{"ops":[{"op":"panel.replace","id":"dockmap","old":"mini","new":"hacked","dock":true}]}""").startsWith("未应用"))
        assertTrue(call(d, "board_apply", """{"ops":[{"op":"panel.set","id":"dockmap","type":"free"}]}""").startsWith("未应用"))

        // board_preset_apply targeting locked panel rolls back atomically (including ThemeMerge!)
        val presetBlocked = call(
            d, "board_preset_apply",
            """{"presetId":"map.grid_floorplan","panelId":"map","overrideState":{"shouldNotPersist":1}}""",
        )
        assertTrue(presetBlocked, presetBlocked.startsWith("未应用"))
        assertTrue("atomic rollback left theme clean", d.currentSnapshot().theme.isEmpty())
        assertNull("atomic rollback left state clean", d.currentSnapshot().state["shouldNotPersist"])

        // Allowed operations: fog (within limits), layer_switch, board_map_units, metadata-only PanelSet
        val fogOk = call(d, "board_map_canvas", """{"action":"fog","panelId":"map","enabled":true,"defaultHidden":true,"reveal":{"from":[0,0],"to":[2,2]}}""")
        assertTrue(fogOk, fogOk.startsWith("已更新图层"))
        val switchOk = call(d, "board_map_canvas", """{"action":"layer_switch","panelId":"map","layerId":"2F"}""")
        assertTrue(switchOk, switchOk.startsWith("已切换"))
        val unitOk = call(d, "board_map_units", """{"panelId":"map","upsert":[{"id":"u1","at":[1,1],"label":"林深"}]}""")
        assertTrue(unitOk, unitOk.startsWith("已更新地图"))
        val titleOk = call(d, "board_apply", """{"ops":[{"op":"panel.set","id":"map","title":"锁定的地图"}]}""")
        assertTrue(titleOk, titleOk.startsWith("已应用"))

        // Invalid fog via raw PanelSet on terrainLocked map is rejected!
        val badFog = lockedMapJson.replace(""""cols":6,"rows":4}""", """"cols":6,"rows":4,"fog":{"enabled":true,"revealedRects":"bad"}}""")
        assertTrue(call(d, "board_apply", """{"ops":[{"op":"panel.set","id":"map","content":${JsonPrimitive(badFog)}}]}""").startsWith("未应用"))
    }

    // ==================== 10-7: Orphan `_map_units` Explicit Cleanup ====================

    @Test
    fun `10-7 orphan _map_units cleanup is explicit, Draft-replay identical, prefix-safe and preserves referenced fields`() = runBlocking {
        val m1 = """{"type":"map","version":2,"layers":[{"id":"1F","cols":4,"rows":4}]}"""
        val m2 = """{"type":"map","version":2,"layers":[{"id":"1F","cols":4,"rows":4}]}"""
        val borrower = """{"type":"map","version":2,"pathsBind":"_map_units.map.paths","layers":[{"id":"1F","cols":4,"rows":4}]}"""
        val freeReader = """<div>reads _map_units.map_free here</div>"""
        val initialState = obj(
            """{
              "_map_units":{
                "map":{"markers":[{"id":"a","col":0,"row":0}],"paths":[{"id":"p","from":"a","to":"a"}],"current":"a","layer":"1F"},
                "map2":{"markers":[{"id":"b","col":1,"row":1}]},
                "map_free":{"markers":[{"id":"c","col":2,"row":2}]}
              }
            }""",
        )
        val baseEdit = BoardSnapshot().apply(
            listOf(
                BoardOp.PanelAdd("map", "M1", BoardPanelType.COMPONENT, m1, null, null, false, false, false, false),
                BoardOp.PanelAdd("map2", "M2", BoardPanelType.COMPONENT, m2, null, null, false, false, false, false),
                BoardOp.PanelAdd("map_free", "MF", BoardPanelType.COMPONENT, m1, null, null, false, false, false, false),
                BoardOp.PanelAdd("other", "Other", BoardPanelType.COMPONENT, borrower, null, null, false, false, false, false),
                BoardOp.PanelAdd("free_panel", "Free", BoardPanelType.FREE, freeReader, null, null, false, false, false, false),
                BoardOp.StateSet(initialState),
            ),
        ) { error("unused") }

        // 1. BoardSnapshot.apply() itself is strictly pure (zero hidden cleanup side effect)
        val pureRemove = baseEdit.snapshot.apply(listOf(BoardOp.PanelRemove("map"))) { baseEdit.newBlobs.getValue(it) }
        assertNotNull("BoardSnapshot.apply must remain pure", pureRemove.snapshot.state["_map_units"]!!.jsonObject["map"])

        // 2. Draft.transact appends explicit cleanup ops:
        //    - Removing "map" preserves `_map_units.map.paths` (referenced by `other`), cleans markers/current/layer,
        //      and NEVER touches "map2" (zero string-prefix collision!).
        //    - Removing "map_free" preserves `_map_units.map_free` because `free_panel` mentions it.
        val d = draft(baseEdit.snapshot, baseEdit.newBlobs)
        assertTrue(call(d, "board_apply", """{"ops":[{"op":"panel.remove","id":"map"}]}""").startsWith("已应用"))
        val store1 = d.currentSnapshot().state["_map_units"]!!.jsonObject
        val mapEntry = store1["map"]!!.jsonObject
        assertNull(mapEntry["markers"])
        assertNull(mapEntry["current"])
        assertNull(mapEntry["layer"])
        assertNotNull("referenced paths field preserved", mapEntry["paths"])
        assertNotNull("map2 untouched (no prefix bug)", store1["map2"])

        assertTrue(call(d, "board_apply", """{"ops":[{"op":"panel.remove","id":"map_free"}]}""").startsWith("已应用"))
        assertNotNull("FREE panel mention conservatively preserves map_free", d.currentSnapshot().state["_map_units"]!!.jsonObject["map_free"])

        // 3. Remove free_panel, other, map2 -> now removing map2 and other cleans all remaining dead keys
        assertTrue(call(d, "board_apply", """{"ops":[{"op":"panel.remove","id":"map2"}]}""").startsWith("已应用"))
        assertNull(d.currentSnapshot().state["_map_units"]!!.jsonObject["map2"])

        // 4. Draft vs commit replay parity: replaying `d.accepted` onto initial base produces byte-identical snapshot!
        val replayed = baseEdit.snapshot.apply(d.accepted) { baseEdit.newBlobs.getValue(it) }
        assertEquals(d.currentSnapshot(), replayed.snapshot)

        // 5. Removing the sole map panel removes `_map_units` key entirely when emptied
        val soloBase = BoardSnapshot().apply(
            listOf(
                BoardOp.PanelAdd("solo", "Solo", BoardPanelType.COMPONENT, m1, null, null, false, false, false, false),
                BoardOp.StateSet(obj("""{"hp":10,"_map_units":{"solo":{"markers":[{"id":"x","col":0,"row":0}]}}}""")),
            ),
        ) { error("unused") }
        val dSolo = draft(soloBase.snapshot, soloBase.newBlobs)
        call(dSolo, "board_apply", """{"ops":[{"op":"panel.remove","id":"solo"}]}""")
        assertNull("_map_units removed when empty", dSolo.currentSnapshot().state["_map_units"])
        assertEquals(10, dSolo.currentSnapshot().state["hp"]!!.jsonPrimitive.int)
        assertEquals(dSolo.currentSnapshot(), soloBase.snapshot.apply(dSolo.accepted) { soloBase.newBlobs.getValue(it) }.snapshot)
    }

    // ==================== 10-5: Branch Write-Lock & Stale-Base Guard ====================

    @Test
    fun `10-5 commitOnBranch rejects stale agent terrain ops after user concurrently locks map`() = runBlocking {
        val dao = InMemoryBoardDAO()
        val repo = BoardRepository(dao, tempFolder.newFolder("repo-assets"))
        val board = repo.createBoard("Test", BoardKind.CONVERSATION, "conv-1")
        val unlockedMap = """{"type":"map","version":2,"layers":[{"id":"1F","cols":6,"rows":4}]}"""
        val rev1 = repo.commit(
            boardId = board.id,
            base = null,
            conversationId = "conv-1",
            anchorMessageId = "m1",
            source = BoardRevisionSource.USER,
            ops = listOf(BoardOp.PanelAdd("map", "Map", BoardPanelType.COMPONENT, unlockedMap, null, null, false, false, false, false)),
        )

        // Agent starts on rev1 and prepares a terrain rewrite
        val baseSnap = rev1.toSnapshot()
        val baseBlobs = repo.loadBlobs(board.id, baseSnap.panels)
        val agentDraft = draft(baseSnap, baseBlobs)
        assertTrue(call(agentDraft, "board_map_canvas", """{"action":"paint","panelId":"map","cells":[{"at":[0,0],"fill":"ok-soft"}]}""").startsWith("已修改"))
        val agentTerrainOps = agentDraft.accepted

        // While agent runs, user edits & locks the terrain (rev2)
        val userLockedMap = """{"type":"map","version":2,"terrainLocked":true,"layers":[{"id":"1F","cols":6,"rows":4,"cells":{"2,2":{"fill":"warn-soft"}}}]}"""
        val rev2 = repo.commit(
            boardId = board.id,
            base = rev1,
            conversationId = "conv-1",
            anchorMessageId = "m1",
            source = BoardRevisionSource.USER,
            ops = listOf(BoardOp.PanelSet(id = "map", content = userLockedMap)),
        )

        // Agent tries to commit stale terrain ops on the branch -> rejected cleanly without overwriting rev2!
        assertThrows(BoardOpException::class.java) {
            runBlocking {
                commitAgent(repo, board.id, rev1.id, agentTerrainOps)
            }
        }
        val headAfterReject = repo.resolve(board.id, "conv-1", listOf("m1"))!!
        assertEquals("user's rev2 must remain head", rev2.id, headAfterReject.id)

        // Meanwhile, an agent that only updates units on top of rev1 succeeds cleanly on top of rev2 preserving user's terrain!
        val unitDraft = draft(baseSnap, baseBlobs)
        assertTrue(call(unitDraft, "board_map_units", """{"panelId":"map","upsert":[{"id":"u1","at":[1,1],"label":"林深"}]}""").startsWith("已更新"))
        val rev3 = commitAgent(repo, board.id, rev1.id, unitDraft.accepted)
        assertEquals(rev2.id, rev3.parentRevisionId)
        val snap3 = rev3.toSnapshot()
        val blobs3 = repo.loadBlobs(board.id, snap3.panels)
        assertTrue("user terrain edit preserved", blobs3[snap3.panels[0].contentHash]!!.contains("warn-soft"))
        assertTrue("agent unit update applied", snap3.state["_map_units"]!!.jsonObject["map"]!!.jsonObject["markers"]!!.jsonArray.size == 1)

        // Also test userLocked set concurrently while agent was running
        val rev4 = repo.commit(
            boardId = board.id,
            base = rev3,
            conversationId = "conv-1",
            anchorMessageId = "m1",
            source = BoardRevisionSource.USER,
            ops = listOf(BoardOp.PanelSet(id = "map", userLocked = true)),
        )
        assertThrows(BoardOpException::class.java) {
            runBlocking {
                commitAgent(repo, board.id, rev3.id, listOf(BoardOp.PanelSet(id = "map", title = "Stale Rename")))
            }
        }
        assertEquals(rev4.id, repo.resolve(board.id, "conv-1", listOf("m1"))!!.id)
    }

    // ==================== 10-4, 10-9, 10-12, 10-19: compileEditorSave ====================

    @Test
    fun `10-4 10-9 10-12 10-19 compileEditorSave targets exact nodePath, preserves hidden units, allocates safe IDs, rebases and converts modes`() {
        val twoMapsPanel = """{
          "type":"tabs",
          "tabs":[
            {"id":"tabA","children":[{"type":"map","version":2,"layers":[{"id":"A1","cols":5,"rows":5}]}]},
            {"id":"tabB","children":[{"type":"map","version":2,"layers":[{"id":"B1","cols":6,"rows":4,"rules":[{"op":"rect_fill","from":[0,0],"to":[5,3],"fill":"surface-low"}]},{"id":"B2","cols":4,"rows":4}]}]}
          ]
        }"""
        val initialState = obj(
            """{
              "_map_units":{
                "dual":{
                  "current":"u_del",
                  "markers":[
                    {"id":"u_vis","layer":"B1","col":1,"row":1,"label":"可见","secretNote":"keep_me","customTag":42},
                    {"id":"u_hidden","layer":"B1","col":4,"row":2,"label":"隐藏","hidden":true},
                    {"id":"u_other","layer":"B2","col":2,"row":2,"label":"二层"},
                    {"id":"u_del","layer":"B1","col":3,"row":1,"label":"待删"}
                  ],
                  "paths":[
                    {"id":"p_keep","from":"u_vis","to":"u_hidden"},
                    {"id":"p_drop","from":"u_vis","to":"u_del"}
                  ]
                }
              }
            }""",
        )
        val baseEdit = BoardSnapshot().apply(
            listOf(
                BoardOp.PanelAdd("dual", "双图", BoardPanelType.COMPONENT, twoMapsPanel, null, null, false, false, false, false),
                BoardOp.StateSet(initialState),
            ),
        ) { error("unused") }

        // 1. Concurrent AI updates fog on B1 while user edits terrain, patches u_vis, creates colliding id "u_hidden", removes u_del -> DISJOINT REBASE succeeds!
        val curTreeObj = Json.parseToJsonElement(twoMapsPanel).jsonObject
        val bMapBefore = BoardMap.walkV2Maps(curTreeObj).first { it.nodePath == "r.t1.0" }.node
        val bLayersWithFog = BoardMap.layers(bMapBefore).map { l ->
            if (l["id"]!!.jsonPrimitive.content == "B1") {
                JsonObject(l + ("fog" to obj("""{"enabled":true,"defaultHidden":true,"revealedRects":[{"from":[0,0],"to":[2,2]}]}""")))
            } else l
        }
        val bMapWithFog = JsonObject(bMapBefore + ("layers" to JsonArray(bLayersWithFog)))
        val curContentWithFog = JsonInstant.encodeToString(
            kotlinx.serialization.json.JsonElement.serializer(),
            BoardMap.replaceV2MapAt(curTreeObj, "r.t1.0", bMapWithFog)!!,
        )
        val curEdit = baseEdit.snapshot.apply(listOf(BoardOp.PanelSet(id = "dual", content = curContentWithFog))) {
            baseEdit.newBlobs.getValue(it)
        }
        val curBlobs = baseEdit.newBlobs + curEdit.newBlobs

        val editedLayer = obj("""{"id":"B1","cols":6,"rows":4,"rules":[{"op":"rect_fill","from":[0,0],"to":[5,3],"fill":"surface-low"}],"cells":{"0,0":null,"2,2":{"fill":"ok-soft"}}}""")
        val outcome = BoardMap.compileEditorSave(
            baseSnapshot = baseEdit.snapshot,
            baseBlobs = baseEdit.newBlobs,
            currentSnapshot = curEdit.snapshot,
            currentBlobs = curBlobs,
            availableAssets = emptySet(),
            availableIcons = emptyMap(),
            req = MapEditSaveRequest(
                requestId = "req1",
                boardId = "b1",
                baseRevisionId = "r1",
                panelId = "dual",
                nodePath = "r.t1.0",
                layerId = "B1",
                terrainChanged = true,
                fogChanged = false,
                terrainLockedChanged = true,
                terrainLocked = true,
                unitsChanged = true,
                layer = editedLayer,
                unitPatches = listOf(obj("""{"id":"u_vis","col":2,"row":3,"label":"改名"}""")),
                unitCreates = listOf(obj("""{"id":"u_hidden","tempId":"tmp1","col":0,"row":0,"label":"新建碰撞测试"}""")),
                unitRemoves = listOf("u_del"),
            ),
        )
        assertTrue("disjoint rebase should apply, got $outcome", outcome is MapEditSaveOutcome.Applied)
        val applied = outcome as MapEditSaveOutcome.Applied
        val allocatedId = applied.createdUnitIds["tmp1"]!!
        assertTrue("must not collide with hidden u_hidden", allocatedId != "u_hidden" && allocatedId.startsWith("u_hidden_"))

        val saved = curEdit.snapshot.apply(applied.ops) { curBlobs.getValue(it) }
        val savedTree = Json.parseToJsonElement((curBlobs + saved.newBlobs).getValue(saved.snapshot.panels[0].contentHash))
        val mapsAfter = BoardMap.walkV2Maps(savedTree).associateBy { it.nodePath }
        assertFalse("sibling map r.t0.0 untouched", BoardMap.isTerrainLocked(mapsAfter["r.t0.0"]!!.node))
        assertTrue("target map r.t1.0 locked", BoardMap.isTerrainLocked(mapsAfter["r.t1.0"]!!.node))
        val b1After = BoardMap.layers(mapsAfter["r.t1.0"]!!.node).first { it["id"]!!.jsonPrimitive.content == "B1" }
        assertTrue("concurrent AI fog preserved by disjoint rebase", BoardMap.isFogEnabled(b1After))
        assertTrue("sparse null erase preserved", b1After["cells"]!!.jsonObject["0,0"] is JsonNull)

        val unitsAfter = saved.snapshot.state["_map_units"]!!.jsonObject["dual"]!!.jsonObject
        val markersAfter = unitsAfter["markers"]!!.jsonArray.associate { it.jsonObject["id"]!!.jsonPrimitive.content to it.jsonObject }
        assertEquals("改名", markersAfter["u_vis"]!!["label"]!!.jsonPrimitive.content)
        assertEquals("keep_me", markersAfter["u_vis"]!!["secretNote"]!!.jsonPrimitive.content)
        assertEquals(42, markersAfter["u_vis"]!!["customTag"]!!.jsonPrimitive.int)
        assertNotNull("hidden unit preserved", markersAfter["u_hidden"])
        assertNotNull("other layer unit preserved", markersAfter["u_other"])
        assertNotNull("newly created non-colliding unit added", markersAfter[allocatedId])
        assertNull("removed unit deleted", markersAfter["u_del"])
        assertEquals(listOf("p_keep"), unitsAfter["paths"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertNull("current cleared when removed", unitsAfter["current"])

        // 2. Same-section conflict returns Conflict unless forceOverwrite = true
        val conflictOutcome = BoardMap.compileEditorSave(
            baseSnapshot = baseEdit.snapshot,
            baseBlobs = baseEdit.newBlobs,
            currentSnapshot = curEdit.snapshot,
            currentBlobs = curBlobs,
            availableAssets = emptySet(),
            availableIcons = emptyMap(),
            req = MapEditSaveRequest(
                requestId = "req2",
                boardId = "b1",
                baseRevisionId = "r1",
                panelId = "dual",
                nodePath = "r.t1.0",
                layerId = "B1",
                fogChanged = true,
                layer = obj("""{"id":"B1","cols":6,"rows":4,"fog":{"enabled":false}}"""),
            ),
        )
        assertTrue("concurrent fog conflict must return Conflict", conflictOutcome is MapEditSaveOutcome.Conflict)

        val forced = BoardMap.compileEditorSave(
            baseSnapshot = baseEdit.snapshot,
            baseBlobs = baseEdit.newBlobs,
            currentSnapshot = curEdit.snapshot,
            currentBlobs = curBlobs,
            availableAssets = emptySet(),
            availableIcons = emptyMap(),
            req = MapEditSaveRequest(
                requestId = "req2b",
                boardId = "b1",
                baseRevisionId = "r1",
                panelId = "dual",
                nodePath = "r.t1.0",
                layerId = "B1",
                fogChanged = true,
                forceOverwrite = true,
                layer = obj("""{"id":"B1","cols":6,"rows":4,"fog":{"enabled":false}}"""),
            ),
        )
        assertTrue("forceOverwrite resolves Conflict", forced is MapEditSaveOutcome.Applied)

        // 3. Grid -> Free conversion converts ALL units on B1 (including hidden u_hidden!) to authoritative x/y without col/row
        val toFree = BoardMap.compileEditorSave(
            baseSnapshot = null,
            baseBlobs = emptyMap(),
            currentSnapshot = saved.snapshot,
            currentBlobs = curBlobs + saved.newBlobs,
            availableAssets = emptySet(),
            availableIcons = emptyMap(),
            req = MapEditSaveRequest(
                requestId = "req3",
                boardId = "b1",
                baseRevisionId = null,
                panelId = "dual",
                nodePath = "r.t1.0",
                layerId = "B1",
                terrainChanged = true,
                layer = obj("""{"id":"B1","grid":{"type":"free","cellSize":32},"worldBounds":{"width":400,"height":300},"vectors":[]}"""),
            ),
        ) as MapEditSaveOutcome.Applied
        val freeApplied = saved.snapshot.apply(toFree.ops) { (curBlobs + saved.newBlobs).getValue(it) }
        val freeMarkers = freeApplied.snapshot.state["_map_units"]!!.jsonObject["dual"]!!.jsonObject["markers"]!!.jsonArray
            .associate { it.jsonObject["id"]!!.jsonPrimitive.content to it.jsonObject }
        val hiddenConverted = freeMarkers["u_hidden"]!!
        assertNotNull("hidden unit got x", hiddenConverted["x"])
        assertNotNull("hidden unit got y", hiddenConverted["y"])
        assertNull("col stripped on free layer", hiddenConverted["col"])
        assertNull("row stripped on free layer", hiddenConverted["row"])
        assertEquals("B1", hiddenConverted["layer"]!!.jsonPrimitive.content)
        // Other layer B2 stays grid col/row untouched
        assertNotNull(freeMarkers["u_other"]!!["col"])

        // 4. Hard limit rejection (>160 vectors / >120 fog shapes)
        val tooManyVecs = (1..161).joinToString(",") { """{"id":"v$it","kind":"rect","x":1,"y":1,"width":5,"height":5}""" }
        val rejVec = BoardMap.compileEditorSave(
            baseSnapshot = null,
            baseBlobs = emptyMap(),
            currentSnapshot = freeApplied.snapshot,
            currentBlobs = curBlobs + saved.newBlobs + freeApplied.newBlobs,
            availableAssets = emptySet(),
            availableIcons = emptyMap(),
            req = MapEditSaveRequest(
                requestId = "req4",
                boardId = "b1",
                baseRevisionId = null,
                panelId = "dual",
                nodePath = "r.t1.0",
                layerId = "B1",
                terrainChanged = true,
                layer = obj("""{"id":"B1","grid":{"type":"free"},"worldBounds":{"width":400,"height":300},"vectors":[$tooManyVecs]}"""),
            ),
        )
        assertTrue("exceeding MAX_VECTORS rejected", rejVec is MapEditSaveOutcome.Rejected)
    }

    // ==================== 10-8 & 10-20: Pack Codec Runtime Version & Icon Metadata ====================

    @Test
    fun `10-8 and 10-20 pack codec sets minRuntimeVersion 2 vs 3 accurately and icon registry emits names and labels`() = runBlocking {
        assertEquals(4, BoardPackEnvelope.CURRENT_RUNTIME_VERSION)

        val plainCard = BoardPackCodec.exportPanel("c1", "Card", BoardPanelType.COMPONENT, """{"type":"text","text":"hi"}""", null, false, false, false, false, false, false)
        val cardEnv = JsonInstant.decodeFromString(BoardPackEnvelope.serializer(), plainCard)
        assertEquals(2, cardEnv.requires.minRuntimeVersion)
        assertEquals("card", cardEnv.presets[0].category)

        val plainGridMap = BoardPackCodec.exportPanel(
            "m_grid", "Grid", BoardPanelType.COMPONENT,
            """{"type":"map","version":2,"layers":[{"id":"1F","cols":6,"rows":4}]}""",
            null, false, false, false, false, false, false,
        )
        val gridEnv = JsonInstant.decodeFromString(BoardPackEnvelope.serializer(), plainGridMap)
        assertEquals(2, gridEnv.requires.minRuntimeVersion)
        assertEquals("map", gridEnv.presets[0].category)
        assertTrue(gridEnv.presets[0].id.startsWith("map."))

        val freeMap = BoardPackCodec.exportPanel(
            "m_free", "Free", BoardPanelType.COMPONENT,
            """{"type":"map","version":2,"layers":[{"id":"L1","grid":{"type":"free"},"worldBounds":{"width":400,"height":300}}]}""",
            null, false, false, false, false, false, false,
        )
        assertEquals(3, JsonInstant.decodeFromString(BoardPackEnvelope.serializer(), freeMap).requires.minRuntimeVersion)

        val fogMap = BoardPackCodec.exportPanel(
            "m_fog", "Fog", BoardPanelType.COMPONENT,
            """{"type":"map","version":2,"layers":[{"id":"L1","cols":6,"rows":4,"fog":{"enabled":true}}]}""",
            null, false, false, false, false, false, false,
        )
        assertEquals(3, JsonInstant.decodeFromString(BoardPackEnvelope.serializer(), fogMap).requires.minRuntimeVersion)

        val lockedMap = BoardPackCodec.exportPanel(
            "m_lock", "Locked", BoardPanelType.COMPONENT,
            """{"type":"map","version":2,"terrainLocked":true,"layers":[{"id":"L1","cols":6,"rows":4}]}""",
            null, false, false, false, false, false, false,
        )
        assertEquals(3, JsonInstant.decodeFromString(BoardPackEnvelope.serializer(), lockedMap).requires.minRuntimeVersion)

        val dockV3 = BoardPackCodec.exportPanel(
            "m_dock3", "Dock3", BoardPanelType.COMPONENT,
            """{"type":"text","text":"card"}""",
            """{"type":"map","version":2,"layers":[{"id":"L1","cols":4,"rows":4,"vectors":[{"id":"v1","kind":"rect","x":0,"y":0,"width":10,"height":10}]}]}""",
            true, false, false, false, false, false,
        )
        assertEquals(3, JsonInstant.decodeFromString(BoardPackEnvelope.serializer(), dockV3).requires.minRuntimeVersion)

        // exportBoard & exportSelection propagate max runtime version
        val editV2 = BoardSnapshot().apply(
            listOf(BoardOp.PanelAdd("m", "M", BoardPanelType.COMPONENT, """{"type":"map","version":2,"layers":[{"id":"1F","cols":4,"rows":4}]}""", null, null, false, false, false, false)),
        ) { "" }
        val bpV2 = JsonInstant.decodeFromString(BoardPackEnvelope.serializer(), BoardPackCodec.exportBoard("B2", "", editV2.snapshot, editV2.newBlobs))
        assertEquals(2, bpV2.requires.minRuntimeVersion)

        val editV3 = BoardSnapshot().apply(
            listOf(BoardOp.PanelAdd("m", "M", BoardPanelType.COMPONENT, """{"type":"map","version":2,"terrainLocked":true,"layers":[{"id":"1F","cols":4,"rows":4}]}""", null, null, false, false, false, false)),
        ) { "" }
        val bpV3 = JsonInstant.decodeFromString(BoardPackEnvelope.serializer(), BoardPackCodec.exportBoard("B3", "", editV3.snapshot, editV3.newBlobs))
        assertEquals(3, bpV3.requires.minRuntimeVersion)

        val selV2 = JsonInstant.decodeFromString(BoardPackEnvelope.serializer(), BoardPackCodec.exportSelection("S2", presets = listOf(gridEnv.presets[0])))
        assertEquals(2, selV2.requires.minRuntimeVersion)
        val selV3 = JsonInstant.decodeFromString(BoardPackEnvelope.serializer(), BoardPackCodec.exportSelection("S3", presets = listOf(gridEnv.presets[0]), blueprints = bpV3.blueprints))
        assertEquals(3, selV3.requires.minRuntimeVersion)

        // BoardPresetRegistry runtimeIconPacksJson emits pack.name and icon labelZh/labelEn
        val assetsRoot = File("src/main/assets").takeIf { it.isDirectory } ?: File("app/src/main/assets")
        val catalog = BoardPresetRegistry(FileBoardAssetSource(assetsRoot), tempFolder.newFolder("u-ico"), BoardModules.BUILTIN).ensureLoaded()
        val rt = Json.parseToJsonElement(catalog.runtimeIconPacksJson).jsonObject["core-map-v1"]!!.jsonObject
        assertTrue("pack.name included", rt["name"]!!.jsonPrimitive.content.isNotBlank())
        val firstIcon = rt["icons"]!!.jsonObject.values.first().jsonObject
        assertTrue("labelZh or labelEn included", firstIcon["labelZh"] != null || firstIcon["labelEn"] != null)
    }

    // ==================== 10-11, 10-12, 10-13: Fog Packing & Free Canvas Tools End-to-End ====================

    @Test
    fun `10-11 packGridFog roundtrips losslessly for both defaultHidden true and false and free fog honors order`() {
        val grid = BoardMap.parseGrid(obj("""{"cols":8,"rows":6}"""))
        // Build a non-trivial region: 4x3 block + isolated cell - hole in middle
        val cells = linkedSetOf<Cell>()
        for (c in 1..4) for (r in 1..3) cells += Cell(c, r)
        cells -= Cell(2, 2)
        cells += Cell(7, 5)

        val packedHidden = BoardMap.packGridFog(grid, cells, defaultHidden = true)
        assertEquals("4x3 minus hole packs into 3 rects", 3, packedHidden["revealedRects"]!!.jsonArray.size)
        assertEquals("left-mid [1,2] and isolated [7,5] pack into 2 single cells", 2, packedHidden["revealedCells"]!!.jsonArray.size)
        for (c in 0 until grid.cols) for (r in 0 until grid.rows) {
            val cell = Cell(c, r)
            assertEquals("defaultHidden=true cell $cell", cell in cells, BoardMap.isCellRevealed(grid, packedHidden, cell))
        }

        val packedVisible = BoardMap.packGridFog(grid, cells, defaultHidden = false)
        assertNotNull(packedVisible["hiddenRects"])
        for (c in 0 until grid.cols) for (r in 0 until grid.rows) {
            val cell = Cell(c, r)
            assertEquals("defaultHidden=false cell $cell", cell !in cells, BoardMap.isCellRevealed(grid, packedVisible, cell))
        }

        // Free fog order: defaultHidden -> legacy revealed* -> ordered shapes (reveal then cover then reveal)
        val freeFog = obj(
            """{
              "enabled":true,"defaultHidden":true,
              "revealedCircles":[{"center":[100,100],"radius":50}],
              "shapes":[
                {"op":"cover","kind":"rect","x":80,"y":80,"width":40,"height":40},
                {"op":"reveal","kind":"circle","center":[100,100],"radius":10}
              ]
            }""",
        )
        assertTrue("inner re-reveal wins", BoardMap.isPointRevealed(freeFog, 100.0, 100.0))
        assertFalse("middle cover overrides legacy circle", BoardMap.isPointRevealed(freeFog, 115.0, 100.0))
        assertTrue("outer legacy circle still revealed", BoardMap.isPointRevealed(freeFog, 140.0, 100.0))
        assertFalse("outside all shapes stays hidden", BoardMap.isPointRevealed(freeFog, 300.0, 300.0))
    }

    @Test
    fun `free canvas tools handle vectors, concave zones, world units, childMap, fog cap and obstacle path queries`() = runBlocking {
        val d = draft()
        val init = call(
            d, "board_map_canvas",
            """{"action":"init","panelId":"coast","title":"海岸","layers":[{
              "id":"main","label":"海岸线","grid":{"type":"free","cellSize":24,"snap":true,"snapSubdiv":2},
              "worldBounds":{"width":480,"height":320},"scale":{"perCell":5,"unit":"米"}
            }]}""",
        )
        assertTrue(init, init.startsWith("已新建地图") && "自由画布 480×320" in init)

        // Paint river bezier, wall polyline, concave C-shape zone
        val paint = call(
            d, "board_map_canvas",
            """{"action":"paint","panelId":"coast",
                "vectors":[
                  {"id":"v_river","kind":"bezier","points":[[0,160],[160,150],[320,170],[480,160]],"strokeWidth":14,"passable":"blocked","label":"溪流"},
                  {"id":"v_wall","kind":"polyline","points":[[240,0],[240,120]],"borderPreset":"wall_thick","label":"北墙"}
                ],
                "zones":[
                  {"id":"z_bay","label":"月牙湾","polygon":[[20,20],[140,20],[140,45],[50,45],[50,115],[140,115],[140,140],[20,140]]}
                ]}""",
        )
        assertTrue(paint, paint.startsWith("已修改自由画布"))
        // No Phase 2 unsupported warning anymore!
        assertFalse("Phase 2 MAP_FREE warning removed", "MAP_FREE" in paint)

        // Place units: one via concave zone interior point, one via float coords with childMap, smooth path
        val uOut = call(
            d, "board_map_units",
            """{"panelId":"coast","upsert":[
              {"id":"lin","zone":"z_bay","label":"林深"},
              {"id":"camp","at":[350.5,240.25],"label":"南营","childMap":"camp_1f"}
            ],"paths":{"upsert":[{"id":"p1","from":"lin","to":"camp","via":[[180,200]],"smooth":true}]},"current":"lin"}""",
        )
        assertTrue(uOut, uOut.startsWith("已更新地图"))
        val markers = d.currentSnapshot().state["_map_units"]!!.jsonObject["coast"]!!.jsonObject["markers"]!!.jsonArray
        val linM = markers[0].jsonObject
        val freeLayer = Json.parseToJsonElement(d.readBlob(d.currentSnapshot().panels[0].contentHash)!!).jsonObject["layers"]!!.jsonArray[0].jsonObject
        val bayZone = freeLayer["zones"]!!.jsonArray[0].jsonObject
        assertTrue("concave zone placement lands strictly inside polygon", BoardMap.pointInFreeZone(bayZone, linM["x"]!!.jsonPrimitive.double, linM["y"]!!.jsonPrimitive.double))
        assertNull("no col on free marker", linM["col"])

        // Free path query detects bezier river obstacle!
        val pathRes = call(d, "board_map_query", """{"panelId":"coast","kind":"path","from":"lin","to":"camp"}""")
        assertTrue(pathRes, "被障碍阻挡" in pathRes && "溪流" in pathRes)

        // Unobstructed segment north of river passes cleanly
        val clearRes = call(d, "board_map_query", """{"panelId":"coast","kind":"path","from":[40,40],"to":[180,40]}""")
        assertTrue(clearRes, "无障碍直通" in clearRes)

        // Free fog action + zone reveal + >120 shape atomic rejection
        val fogOk = call(
            d, "board_map_canvas",
            """{"action":"fog","panelId":"coast","enabled":true,"defaultHidden":true,"reveal":[{"zone":"z_bay"},{"kind":"circle","center":[350,240],"radius":30}]}""",
        )
        assertTrue(fogOk, fogOk.startsWith("已更新图层") && "2 个形状" in fogOk)

        val desc = call(d, "board_map_query", """{"panelId":"coast","kind":"describe"}""")
        assertTrue(desc, "自由画布 480×320" in desc && "战争迷雾：已开启" in desc && "溪流" in desc && "→子图:camp_1f" in desc)

        val near = call(d, "board_map_query", """{"panelId":"coast","kind":"near","from":"lin","radius":4}""")
        assertTrue(near, "林深 所在：月牙湾" in near)

        val tooManyShapes = (1..121).joinToString(",") { """{"kind":"circle","center":[10,10],"radius":5}""" }
        val fogRej = call(d, "board_map_canvas", """{"action":"fog","panelId":"coast","reveal":[$tooManyShapes]}""")
        assertTrue("exceeding MAX_FOG_SHAPES atomically rejected", fogRej.startsWith("未应用"))

        // Regrid free -> square converts markers cleanly to col/row without x/y
        val toSq = call(d, "board_map_canvas", """{"action":"grid","panelId":"coast","cols":12,"rows":8,"grid":{"type":"square"}}""")
        assertTrue(toSq, "方格 12×8" in toSq)
        val sqMarkers = d.currentSnapshot().state["_map_units"]!!.jsonObject["coast"]!!.jsonObject["markers"]!!.jsonArray
        for (m in sqMarkers.map { it.jsonObject }) {
            assertNotNull("col set after free->square", m["col"])
            assertNotNull("row set after free->square", m["row"])
            assertNull("x removed after free->square", m["x"])
            assertNull("y removed after free->square", m["y"])
        }
    }
}
