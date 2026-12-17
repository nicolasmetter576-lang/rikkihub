package me.rerere.rikkihub.ui.pages.chat.board

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkihub.data.board.BoardAssetOrigin
import me.rerere.rikkihub.data.board.BoardKind
import me.rerere.rikkihub.data.board.BoardLayout
import me.rerere.rikkihub.data.board.BoardMap
import me.rerere.rikkihub.data.board.BoardMapTarget
import me.rerere.rikkihub.data.board.BoardMode
import me.rerere.rikkihub.data.board.BoardModules
import me.rerere.rikkihub.data.board.BoardOp
import me.rerere.rikkihub.data.board.BoardOpException
import me.rerere.rikkihub.data.board.BoardPackCodec
import me.rerere.rikkihub.data.board.BoardPanelType
import me.rerere.rikkihub.data.board.BoardPresetRegistry
import me.rerere.rikkihub.data.board.BoardRevisionSource
import me.rerere.rikkihub.data.board.BoardSettings
import me.rerere.rikkihub.data.board.BoardSnapshot
import me.rerere.rikkihub.data.board.BoardStateFilter
import me.rerere.rikkihub.data.board.EntityMapActions
import me.rerere.rikkihub.data.board.FileBoardAssetSource
import me.rerere.rikkihub.data.board.MapEditSaveRequest
import me.rerere.rikkihub.data.board.apply
import me.rerere.rikkihub.data.board.boardPayload
import me.rerere.rikkihub.data.board.expandUserOpsWithOrphanCleanup
import me.rerere.rikkihub.data.board.resolveEntityMapActions
import me.rerere.rikkihub.data.db.dao.BoardBindingRow
import me.rerere.rikkihub.data.db.dao.BoardDAO
import me.rerere.rikkihub.data.db.dao.BoardHistoryRow
import me.rerere.rikkihub.data.db.dao.BoardRevisionRefRow
import me.rerere.rikkihub.data.db.entity.BoardAssistantBindingEntity
import me.rerere.rikkihub.data.db.entity.BoardBlobEntity
import me.rerere.rikkihub.data.db.entity.BoardConversationBindingEntity
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.db.entity.BoardRevisionEntity
import me.rerere.rikkihub.data.db.entity.BoardSessionEntity
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.BoardView
import me.rerere.rikkihub.data.repository.toSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ChatBoardPhase3BridgeTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun obj(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

    private fun assetsRoot(): File =
        File("src/main/assets").takeIf { it.isDirectory } ?: File("app/src/main/assets")

    @Test
    fun `panels survive append but retire their sandbox on alternate replies and truncation`() {
        val frame = BoardFrameOwner()
        val initial = frame.forPath(emptyList())
        assertEquals(initial, frame.forPath(listOf("root", "first")))
        assertEquals(initial, frame.forPath(listOf("root", "first")))
        val sibling = frame.forPath(listOf("root", "other"))
        assertFalse(initial == sibling)
        assertEquals(sibling, frame.forPath(listOf("root", "other", "more")))
        val shortened = frame.forPath(listOf("root"))
        assertFalse(sibling == shortened)
        assertEquals(shortened, frame.forPath(listOf("root", "first")))
        assertFalse(initial == shortened)
    }

    @Test
    fun `map status binds dirty state and save request to one editor`() {
        val opened = BoardMessage.parse(
            """{"type":"mapEditorState","editing":true,"opening":true,"editorSessionId":"ed","panelId":"map"}"""
        )
        assertEquals(BoardMessage.MapEditorState(true, false, "map", "ed", opening = true), opened)
        val status = BoardMessage.parse(
            """{"type":"mapEditorState","editing":true,"dirty":true,"panelId":"map","editorSessionId":"ed","requestId":"req"}"""
        )
        assertEquals(BoardMessage.MapEditorState(true, true, "map", "ed", "req"), status)
    }

    @Test
    fun `view retains the resolved path and an invalidated edit cannot publish on a sibling branch`() = runBlocking {
        val dao = InMemoryBoardDao()
        val repository = BoardRepository(dao, tempFolder.newFolder("assets"))
        val board = repository.createBoard("Routes", BoardKind.CONVERSATION, "chat")
        val first = repository.commit(
            board.id, null, "chat", "first", BoardRevisionSource.USER,
            listOf(BoardOp.StateSet(obj("""{"value":1}"""))),
        )
        val path = listOf("root", "first")
        val rendered = repository.observeView("chat", "assistant", flowOf(path)).first()!!
        val sibling = repository.observeView("chat", "assistant", flowOf(listOf("root", "second"))).first()!!
        assertEquals(path, rendered.resolvedPath)
        assertEquals(first.id, rendered.revision?.id)
        assertEquals(listOf("root", "second"), sibling.resolvedPath)
        val refused = runCatching {
            repository.tryCommitOnBranch(
                board.id, "chat", path, "first", BoardRevisionSource.USER,
                beforeCommit = {
                    if (rendered.resolvedPath != sibling.resolvedPath) throw BoardOpException("branch changed")
                },
            ) { _, _, _ -> listOf(BoardOp.StateSet(obj("""{"value":2}"""))) }
        }
        assertTrue(refused.exceptionOrNull() is BoardOpException)
        assertEquals(listOf(first.id), dao.revisions.keys.toList())
        assertEquals(first.id, repository.getBoard(board.id)?.headRevisionId)
    }

    // ==================== 1. BoardMessage parsing & preflight limits ====================

    @Test
    fun `BoardMessage parses all Phase 3 variants and enforces 160KB size and 32 depth preflight`() {
        assertEquals(
            BoardMessage.OpenEntity("loc:inn", fromPanelId = "map1"),
            BoardMessage.parse("""{"type":"openEntity","entityId":"loc:inn","fromPanelId":"map1"}"""),
        )
        assertEquals(
            BoardMessage.OpenEntity("loc:inn", fromPanelId = null),
            BoardMessage.parse("""{"type":"openEntity","entityId":"loc:inn"}"""),
        )
        assertEquals(
            BoardMessage.MapEditorState(editing = true, dirty = true, panelId = "map1"),
            BoardMessage.parse("""{"type":"mapEditorState","editing":true,"dirty":true,"panelId":"map1"}"""),
        )
        assertEquals(
            BoardMessage.OpenFocusEdit(panelId = "map1", nodePath = "r", layerId = "1F"),
            BoardMessage.parse("""{"type":"openFocusEdit","panelId":"map1","nodePath":"r","layerId":"1F"}"""),
        )
        assertEquals(
            BoardMessage.EnableGm(panelId = "map1"),
            BoardMessage.parse("""{"type":"enableGm","panelId":"map1"}"""),
        )
        assertEquals(
            BoardMessage.ExportMap(panelId = "map1", title = "1F", content = """{"type":"map","version":2}""", editorSessionId = "ed_1"),
            BoardMessage.parse("""{"type":"exportMap","editorSessionId":"ed_1","panelId":"map1","title":"1F","content":"{\"type\":\"map\",\"version\":2}"}"""),
        )

        val saveJson = """{
          "type":"mapEditSave",
          "requestId":"req_1",
          "editorSessionId":"ed_42",
          "boardId":"b1",
          "baseRevisionId":"rev_0",
          "panelId":"map1",
          "nodePath":"r",
          "layerId":"1F",
          "terrainChanged":true,
          "fogChanged":false,
          "terrainLockedChanged":true,
          "unitsChanged":true,
          "forceOverwrite":false,
          "terrainLocked":true,
          "layer":{"id":"1F","cols":6,"rows":4},
          "unitPatches":[{"id":"u1","col":2,"row":1}],
          "unitCreates":[{"tempId":"t1","label":"Scout","col":1,"row":1}],
          "unitRemoves":["u_old"],
          "currentChanged":true,
          "current":"u1"
        }"""
        val parsedSave = BoardMessage.parse(saveJson) as? BoardMessage.MapEditSave
        assertNotNull(parsedSave)
        assertEquals("ed_42", parsedSave!!.editorSessionId)
        assertEquals("req_1", parsedSave.request.requestId)
        assertEquals("b1", parsedSave.request.boardId)
        assertEquals("rev_0", parsedSave.request.baseRevisionId)
        assertEquals("map1", parsedSave.request.panelId)
        assertEquals("r", parsedSave.request.nodePath)
        assertEquals("1F", parsedSave.request.layerId)
        assertTrue(parsedSave.request.terrainChanged)
        assertFalse(parsedSave.request.fogChanged)
        assertTrue(parsedSave.request.terrainLockedChanged)
        assertEquals(true, parsedSave.request.terrainLocked)
        assertTrue(parsedSave.request.unitsChanged)
        assertEquals(1, parsedSave.request.unitPatches.size)
        assertEquals(1, parsedSave.request.unitCreates.size)
        assertEquals(listOf("u_old"), parsedSave.request.unitRemoves)
        assertTrue(parsedSave.request.currentChanged)
        assertEquals("u1", parsedSave.request.current)

        // Missing required fields rejected cleanly
        assertNull(BoardMessage.parse("""{"type":"mapEditSave","requestId":"r1","panelId":"map1"}"""))
        assertNull(BoardMessage.parse("""{"type":"exportMap","panelId":"map1","content":"{}"}"""))

        // Size preflight (> 160 KB) rejected cleanly without throwing
        val oversized = """{"type":"fill","text":"${"a".repeat(MAX_BRIDGE_MESSAGE_BYTES + 16)}"}"""
        assertFalse(BoardMessage.withinRawLimits(oversized))
        assertNull(BoardMessage.parse(oversized))

        // Nesting depth preflight (> 32) rejected cleanly without StackOverflowError
        val deep = """{"type":"setState","patch":${"{\"a\":".repeat(40)}1${"}".repeat(40)}}"""
        assertFalse(BoardMessage.withinRawLimits(deep))
        assertNull(BoardMessage.parse(deep))
    }

    // ==================== 2. boardPayload() fog projection on body, dock & state ====================

    @Test
    fun `boardPayload projects fogged v2 maps in body and dock and filters fogged markers in player view`() {
        val foggedMap = """{
          "type":"map","version":2,
          "layers":[{
            "id":"1F","cols":6,"rows":4,
            "rules":[{"op":"rect_fill","from":[0,0],"to":[5,3],"fill":"surface-low"}],
            "zones":[
              {"id":"entry","label":"入口","from":[0,0],"to":[1,1]},
              {"id":"vault","label":"密室","from":[4,2],"to":[5,3]}
            ],
            "fog":{"enabled":true,"defaultHidden":true,"revealedRects":[{"from":[0,0],"to":[1,1]}]}
          }]
        }"""
        val blobs = mutableMapOf<String, String>()
        val edit = BoardSnapshot().apply(
            listOf(
                BoardOp.PanelAdd(
                    id = "map1",
                    title = "Map",
                    type = BoardPanelType.COMPONENT,
                    content = foggedMap,
                    dock = foggedMap,
                    index = null,
                    pinned = true,
                    collapsed = false,
                    background = false,
                    bare = false,
                ),
                BoardOp.StateSet(
                    obj(
                        """{
                          "_map_units":{
                            "map1":{
                              "markers":[
                                {"id":"u_vis","layer":"1F","col":0,"row":0,"label":"Visible"},
                                {"id":"u_fog","layer":"1F","col":5,"row":3,"label":"SecretBoss"}
                              ],
                              "paths":[{"from":"u_vis","to":"u_fog"}],
                              "current":"u_fog"
                            }
                          }
                        }"""
                    )
                ),
            ),
        ) { blobs.getValue(it) }
        blobs += edit.newBlobs

        val boardEntity = BoardEntity(id = "b1", name = "B1", kind = "CONVERSATION", createdAt = 1L, updatedAt = 1L)
        val playerView = BoardView(
            board = boardEntity,
            settings = BoardSettings(revealHidden = false),
            layout = BoardLayout(),
            revision = null,
            snapshot = edit.snapshot,
            blobs = blobs,
            updatedElsewhere = false,
        )
        val playerPayload = boardPayload(playerView, BoardMode.FOCUS, emptyMap(), emptyMap())
        val playerPanel = playerPayload["panels"]!!.jsonArray[0].jsonObject
        val playerBody = playerPanel["content"]!!.jsonPrimitive.content
        val playerDock = playerPanel["dock"]!!.jsonPrimitive.content
        assertFalse("Secret zone stripped from body", playerBody.contains("密室"))
        assertFalse("Secret zone stripped from dock", playerDock.contains("密室"))
        val playerUnits = playerPayload["state"]!!.jsonObject["_map_units"]!!.jsonObject["map1"]!!.jsonObject
        val playerMarkers = playerUnits["markers"]!!.jsonArray
        assertEquals(1, playerMarkers.size)
        assertEquals("u_vis", playerMarkers[0].jsonObject["id"]!!.jsonPrimitive.content)
        assertTrue("Path to fogged marker stripped", playerUnits["paths"]!!.jsonArray.isEmpty())
        assertNull("Fogged current cleared", playerUnits["current"])

        // GM view preserves raw map content, dock, and all markers
        val gmView = playerView.copy(settings = BoardSettings(revealHidden = true))
        val gmPayload = boardPayload(gmView, BoardMode.FOCUS, emptyMap(), emptyMap())
        val gmPanel = gmPayload["panels"]!!.jsonArray[0].jsonObject
        assertTrue(gmPanel["content"]!!.jsonPrimitive.content.contains("密室"))
        assertTrue(gmPanel["dock"]!!.jsonPrimitive.content.contains("密室"))
        assertEquals(2, gmPayload["state"]!!.jsonObject["_map_units"]!!.jsonObject["map1"]!!.jsonObject["markers"]!!.jsonArray.size)
    }

    // ==================== 3. User-commit orphan `_map_units` cleanup ====================

    @Test
    fun `expandUserOpsWithOrphanCleanup appends explicit StateMerge when deleting a map panel`() {
        val mapJson = """{"type":"map","version":2,"layers":[{"id":"1F","cols":4,"rows":4}]}"""
        val blobs = mutableMapOf<String, String>()
        val edit = BoardSnapshot().apply(
            listOf(
                BoardOp.PanelAdd("map1", "Map 1", BoardPanelType.COMPONENT, mapJson, null, null, false, false, false, false),
                BoardOp.PanelAdd("map2", "Map 2", BoardPanelType.COMPONENT, mapJson, null, null, false, false, false, false),
                BoardOp.StateSet(
                    obj(
                        """{
                          "_map_units":{
                            "map1":{"markers":[{"id":"u1","layer":"1F","col":1,"row":1}]},
                            "map2":{"markers":[{"id":"u2","layer":"1F","col":2,"row":2}]}
                          }
                        }"""
                    )
                ),
            ),
        ) { blobs.getValue(it) }
        blobs += edit.newBlobs

        val expanded = expandUserOpsWithOrphanCleanup(edit.snapshot, blobs, listOf(BoardOp.PanelRemove("map1")))
        assertEquals("Expected PanelRemove + cleanup StateMerge", 2, expanded.size)
        val after = edit.snapshot.apply(expanded) { blobs.getValue(it) }
        val units = after.snapshot.state["_map_units"]!!.jsonObject
        assertFalse("map1 orphan deleted", "map1" in units)
        assertTrue("map2 live units preserved", "map2" in units)

        // Removing the second map cleans up _map_units root key completely
        val afterBlobs = blobs + after.newBlobs
        val expanded2 = expandUserOpsWithOrphanCleanup(after.snapshot, afterBlobs, listOf(BoardOp.PanelRemove("map2")))
        val finalEdit = after.snapshot.apply(expanded2) { afterBlobs.getValue(it) }
        assertNull(finalEdit.snapshot.state["_map_units"])

        // Pure StateMerge does not add cleanup ops
        val stateOnly = listOf(BoardOp.StateMerge(obj("""{"hp":10}""")))
        assertEquals(stateOnly, expandUserOpsWithOrphanCleanup(edit.snapshot, blobs, stateOnly))
    }

    // ==================== 4. Atomic compileAndCommitMapEditSave ====================

    @Test
    fun `compileAndCommitMapEditSave commits atomic USER revision and skips DB write on no-op, conflict, or rejection`() = runBlocking {
        val dao = InMemoryBoardDao()
        val repo = BoardRepository(dao, tempFolder.newFolder("assets"))
        val board = repo.createBoard("Test", me.rerere.rikkihub.data.board.BoardKind.CONVERSATION, "c1")
        val mapJson = """{
          "type":"map","version":2,"iconPack":"core-map-v1",
          "layers":[{"id":"1F","cols":6,"rows":4,"cells":{},"edges":{},"zones":[]}]
        }"""
        val initRev = repo.commit(
            boardId = board.id,
            base = null,
            conversationId = "c1",
            anchorMessageId = "m1",
            source = BoardRevisionSource.AGENT,
            ops = listOf(
                BoardOp.PanelAdd("map1", "Map", BoardPanelType.COMPONENT, mapJson, null, null, false, false, false, false),
                BoardOp.StateSet(
                    obj(
                        """{
                          "_map_units":{
                            "map1":{
                              "markers":[
                                {"id":"u_vis","layer":"1F","col":1,"row":1,"label":"Hero"},
                                {"id":"u_hid","layer":"1F","col":4,"row":2,"label":"Hidden","hidden":true}
                              ]
                            }
                          }
                        }"""
                    )
                ),
            ),
        )
        val initSnap = initRev.toSnapshot()
        val initBlobs = repo.loadBlobs(board.id, initSnap.panels)
        val revCountBefore = dao.revisions.size

        // 1) No-op save: returns ok and writes ZERO new DB revisions
        val noopAck = compileAndCommitMapEditSave(
            repository = repo,
            boardId = board.id,
            conversationId = "c1",
            pathMessageIds = listOf("m1"),
            anchorMessageId = "m1",
            baseSnapshot = initSnap,
            baseBlobs = initBlobs,
            availableAssets = emptySet(),
            availableIcons = emptyMap(),
            request = MapEditSaveRequest(
                requestId = "req_noop",
                boardId = board.id,
                baseRevisionId = initRev.id,
                panelId = "map1",
                nodePath = "r",
                layerId = "1F",
            ),
        )
        assertEquals("ok", noopAck.status)
        assertEquals(revCountBefore, dao.revisions.size)

        // 2) Valid save with terrainLock + created unit: writes 1 USER revision, preserves hidden unit
        val okAck = compileAndCommitMapEditSave(
            repository = repo,
            boardId = board.id,
            conversationId = "c1",
            pathMessageIds = listOf("m1"),
            anchorMessageId = "m1",
            baseSnapshot = initSnap,
            baseBlobs = initBlobs,
            availableAssets = emptySet(),
            availableIcons = emptyMap(),
            request = MapEditSaveRequest(
                requestId = "req_ok",
                boardId = board.id,
                baseRevisionId = initRev.id,
                panelId = "map1",
                nodePath = "r",
                layerId = "1F",
                terrainLockedChanged = true,
                terrainLocked = true,
                unitsChanged = true,
                unitCreates = listOf(obj("""{"tempId":"tmp_1","id":"u_hid","label":"NewGuy","col":2,"row":2}""")),
            ),
        )
        assertEquals("ok", okAck.status)
        assertEquals(revCountBefore + 1, dao.revisions.size)
        val newId = okAck.createdIds["tmp_1"]
        assertNotNull(newId)
        assertTrue("Must allocate non-colliding ID against hidden u_hid", newId != "u_hid")
        val latestRev = repo.resolve(board.id, "c1", listOf("m1"))!!
        assertEquals(BoardRevisionSource.USER.name, latestRev.source)
        val latestMarkers = latestRev.toSnapshot().state["_map_units"]!!.jsonObject["map1"]!!.jsonObject["markers"]!!.jsonArray
        assertEquals(3, latestMarkers.size)
        assertTrue("Hidden unit preserved", latestMarkers.any { it.jsonObject["id"]!!.jsonPrimitive.content == "u_hid" })

        // 3) Conflicting save against stale base (concurrent terrainLock changed): returns conflict, ZERO DB write
        val conflictAck = compileAndCommitMapEditSave(
            repository = repo,
            boardId = board.id,
            conversationId = "c1",
            pathMessageIds = listOf("m1"),
            anchorMessageId = "m1",
            baseSnapshot = initSnap,
            baseBlobs = initBlobs,
            availableAssets = emptySet(),
            availableIcons = emptyMap(),
            request = MapEditSaveRequest(
                requestId = "req_conflict",
                boardId = board.id,
                baseRevisionId = initRev.id,
                panelId = "map1",
                nodePath = "r",
                layerId = "1F",
                terrainLockedChanged = true,
                terrainLocked = false,
            ),
        )
        assertEquals("conflict", conflictAck.status)
        assertEquals(revCountBefore + 1, dao.revisions.size)

        // 4) Rejected save (unsafe CSS fill): returns rejected, ZERO DB write
        val latestSnap = latestRev.toSnapshot()
        val latestBlobs = repo.loadBlobs(board.id, latestSnap.panels)
        val rejectedAck = compileAndCommitMapEditSave(
            repository = repo,
            boardId = board.id,
            conversationId = "c1",
            pathMessageIds = listOf("m1"),
            anchorMessageId = "m1",
            baseSnapshot = latestSnap,
            baseBlobs = latestBlobs,
            availableAssets = emptySet(),
            availableIcons = emptyMap(),
            request = MapEditSaveRequest(
                requestId = "req_reject",
                boardId = board.id,
                baseRevisionId = latestRev.id,
                panelId = "map1",
                nodePath = "r",
                layerId = "1F",
                terrainChanged = true,
                layer = obj("""{"id":"1F","cols":6,"rows":4,"cells":{"0,0":{"fill":"url(javascript:evil)"}}}"""),
            ),
        )
        assertEquals("rejected", rejectedAck.status)
        assertEquals(revCountBefore + 1, dao.revisions.size)
    }

    // ==================== 5. BoardPackCodec.exportPanel declares referenced iconPacks ====================

    @Test
    fun `exportPanel declares referenced iconPacks and minRuntimeVersion 3 for free maps`() = runBlocking {
        val registry = BoardPresetRegistry(
            assetSource = FileBoardAssetSource(assetsRoot()),
            userRoot = tempFolder.newFolder("user-board"),
            modules = BoardModules.BUILTIN,
        )
        val catalog = registry.ensureLoaded()
        val freeMapJson = """{
          "type":"map","version":2,"iconPack":"core-map-v1","terrainLocked":true,
          "layers":[{"id":"main","cols":10,"rows":8,"worldBounds":{"width":320,"height":240},"grid":{"type":"free","cellSize":24},"vectors":[]}]
        }"""
        val exported = BoardPackCodec.exportPanel(
            panelId = "world",
            title = "Free World",
            type = BoardPanelType.COMPONENT,
            content = freeMapJson,
            dock = null,
            pinned = false,
            collapsed = false,
            background = false,
            bare = false,
            dockOnly = false,
            tray = false,
        )
        val inspected = BoardPackCodec(registry).inspectAgainst(exported, catalog)
        assertEquals(3, inspected.envelope.requires.minRuntimeVersion)
        assertTrue("core-map-v1" in inspected.envelope.requires.iconPacks)
        assertEquals("map", inspected.envelope.presets.single().category)
        assertTrue("core-map-v1" in inspected.envelope.presets.single().requires.iconPacks)
        assertFalse(inspected.containsCustomScript)
    }

    // ==================== 6. resolveEntityMapActions fog guard & childMap resolution ====================

    @Test
    fun `resolveEntityMapActions hides locate and childMap for fogged entities and prefers fromPanelId`() {
        val mapA = """{
          "type":"map","version":2,
          "layers":[
            {"id":"town","cols":6,"rows":4,"fog":{"enabled":true,"defaultHidden":true,"revealedRects":[{"from":[0,0],"to":[1,1]}]}},
            {"id":"inn","cols":4,"rows":4}
          ]
        }"""
        val mapB = """{
          "type":"map","version":2,
          "layers":[{"id":"inn","cols":4,"rows":4},{"id":"cellar","cols":4,"rows":4}]
        }"""
        val blobs = mutableMapOf<String, String>()
        val edit = BoardSnapshot().apply(
            listOf(
                BoardOp.PanelAdd("mapA", "Town", BoardPanelType.COMPONENT, mapA, null, null, false, false, false, false),
                BoardOp.PanelAdd("mapB", "Other", BoardPanelType.COMPONENT, mapB, null, null, false, false, false, false),
                BoardOp.StateSet(
                    obj(
                        """{
                          "_entities":{
                            "loc:inn":{"name":"Inn","childMap":"inn"},
                            "loc:secret":{"name":"Secret","childMap":{"panelId":"mapB","layerId":"cellar"}}
                          },
                          "_map_units":{
                            "mapA":{
                              "markers":[
                                {"id":"m_inn","entityId":"loc:inn","layer":"town","col":0,"row":0},
                                {"id":"m_sec","entityId":"loc:secret","layer":"town","col":5,"row":3}
                              ]
                            }
                          }
                        }"""
                    )
                ),
            ),
        ) { blobs.getValue(it) }
        blobs += edit.newBlobs

        val fPlayer = BoardStateFilter.filterForViewer(edit.snapshot.state, revealHidden = false, emitRedactedFlags = true)
        val fogState = BoardMap.fogFilterState(edit.snapshot, blobs, fPlayer.state, revealHidden = false, fPlayer.omittedEntityIds)
        val entities = fogState["_entities"]!!.jsonObject

        // Fogged entity: both locate and childMap MUST be hidden in player view
        val secretPlayer = resolveEntityMapActions(
            snapshot = edit.snapshot,
            blobs = blobs,
            fogFilteredState = fogState,
            revealHidden = false,
            entityId = "loc:secret",
            entity = entities["loc:secret"]!!.jsonObject,
            fromPanelId = "mapA",
        )
        assertFalse("Fogged entity must hide locate", secretPlayer.showLocate)
        assertNull("Fogged entity must hide childMap", secretPlayer.childMapTarget)

        // Same entity in GM view: both locate and cross-panel childMap visible
        val secretGm = resolveEntityMapActions(
            snapshot = edit.snapshot,
            blobs = blobs,
            fogFilteredState = edit.snapshot.state,
            revealHidden = true,
            entityId = "loc:secret",
            entity = entities["loc:secret"]!!.jsonObject,
            fromPanelId = "mapA",
        )
        assertTrue(secretGm.showLocate)
        assertEquals(BoardMapTarget("mapB", "cellar"), secretGm.childMapTarget)

        // Bare string childMap "inn" prefers fromPanelId ("mapB" vs "mapA")
        val fromB = resolveEntityMapActions(
            snapshot = edit.snapshot,
            blobs = blobs,
            fogFilteredState = fogState,
            revealHidden = false,
            entityId = "loc:inn",
            entity = entities["loc:inn"]!!.jsonObject,
            fromPanelId = "mapB",
        )
        assertTrue(fromB.showLocate)
        assertEquals(BoardMapTarget("mapB", "inn"), fromB.childMapTarget)

        val fromA = resolveEntityMapActions(
            snapshot = edit.snapshot,
            blobs = blobs,
            fogFilteredState = fogState,
            revealHidden = false,
            entityId = "loc:inn",
            entity = entities["loc:inn"]!!.jsonObject,
            fromPanelId = "mapA",
        )
        assertEquals(BoardMapTarget("mapA", "inn"), fromA.childMapTarget)
    }

    private class InMemoryBoardDao : BoardDAO {
        val boards = linkedMapOf<String, BoardEntity>()
        val revisions = linkedMapOf<String, BoardRevisionEntity>()
        val blobs = linkedMapOf<Pair<String, String>, BoardBlobEntity>()
        val sessions = linkedMapOf<Pair<String, String>, BoardSessionEntity>()
        val convBindings = linkedMapOf<String, BoardConversationBindingEntity>()
        val asstBindings = linkedMapOf<String, BoardAssistantBindingEntity>()
        private val tick = MutableStateFlow(0)

        override fun observeBoard(id: String): Flow<BoardEntity?> = tick.map { boards[id] }
        override suspend fun getBoard(id: String): BoardEntity? = boards[id]
        override suspend fun getBoardIds(): List<String> = boards.keys.toList()
        override suspend fun getConversationBoards(conversationId: String): List<BoardEntity> =
            boards.values.filter { it.ownerConversationId == conversationId }
        override fun observePersistentBoards(): Flow<List<BoardEntity>> = tick.map { boards.values.filter { it.kind == "PERSISTENT" } }
        override suspend fun insertBoard(board: BoardEntity) { boards[board.id] = board; tick.value++ }
        override suspend fun upsertBoard(board: BoardEntity) { boards[board.id] = board; tick.value++ }
        override suspend fun deleteBoard(id: String) { boards.remove(id); tick.value++ }
        override suspend fun setHead(boardId: String, revisionId: String, now: Long) {
            boards[boardId] = boards.getValue(boardId).copy(headRevisionId = revisionId, updatedAt = now)
            tick.value++
        }
        override suspend fun insertRevision(revision: BoardRevisionEntity) { revisions[revision.id] = revision; tick.value++ }
        override suspend fun getRevision(id: String): BoardRevisionEntity? = revisions[id]
        override suspend fun getAllRevisions(boardId: String): List<BoardRevisionEntity> =
            revisions.values.filter { it.boardId == boardId }.sortedBy { it.createdAt }
        override fun observeRevisionRefs(boardId: String, conversationId: String): Flow<List<BoardRevisionRefRow>> =
            tick.map { getRevisionRefs(boardId, conversationId) }
        override suspend fun getRevisionRefs(boardId: String, conversationId: String): List<BoardRevisionRefRow> =
            revisions.values.filter { it.boardId == boardId && it.conversationId == conversationId }
                .sortedBy { it.createdAt }
                .map { BoardRevisionRefRow(it.id, it.conversationId, it.anchorMessageId, it.createdAt) }
        override fun observeHistory(boardId: String, limit: Int): Flow<List<BoardHistoryRow>> =
            tick.map {
                revisions.values.filter { it.boardId == boardId }.sortedByDescending { it.createdAt }.take(limit)
                    .map { BoardHistoryRow(it.id, it.conversationId, it.createdAt, it.source, it.note) }
            }
        override suspend fun insertBlobs(blobs: List<BoardBlobEntity>) { blobs.forEach { this.blobs[it.boardId to it.hash] = it } }
        override suspend fun getBlobs(boardId: String, hashes: List<String>): List<BoardBlobEntity> =
            hashes.mapNotNull { blobs[boardId to it] }
        override suspend fun getAllBlobs(boardId: String): List<BoardBlobEntity> =
            blobs.values.filter { it.boardId == boardId }
        override fun observeConversationBinding(conversationId: String): Flow<BoardConversationBindingEntity?> =
            tick.map { convBindings[conversationId] }
        override suspend fun getConversationBinding(conversationId: String): BoardConversationBindingEntity? = convBindings[conversationId]
        override suspend fun upsertConversationBinding(binding: BoardConversationBindingEntity) { convBindings[binding.conversationId] = binding; tick.value++ }
        override suspend fun deleteConversationBinding(conversationId: String) { convBindings.remove(conversationId); tick.value++ }
        override fun observeConversationBindingCount(boardId: String): Flow<Int> = tick.map { convBindings.values.count { it.boardId == boardId } }
        override suspend fun boardBindings(boardId: String) =
            asstBindings.values.filter { it.boardId == boardId }.map { BoardBindingRow(it.assistantId, null) } +
                convBindings.values.filter { it.boardId == boardId }.map { BoardBindingRow(it.conversationId, it.conversationId) }
        override suspend fun referencesAsset(boardId: String, name: String) =
            getAllRevisions(boardId).any { name in it.state || name in it.theme } || getAllBlobs(boardId).any { name in it.content }
        override fun observeAssistantBinding(assistantId: String): Flow<BoardAssistantBindingEntity?> = tick.map { asstBindings[assistantId] }
        override suspend fun getAssistantBinding(assistantId: String): BoardAssistantBindingEntity? = asstBindings[assistantId]
        override suspend fun upsertAssistantBinding(binding: BoardAssistantBindingEntity) { asstBindings[binding.assistantId] = binding; tick.value++ }
        override suspend fun deleteAssistantBinding(assistantId: String) { asstBindings.remove(assistantId); tick.value++ }
        override fun observeAssistantBindingsOf(boardId: String): Flow<List<BoardAssistantBindingEntity>> =
            tick.map { asstBindings.values.filter { it.boardId == boardId } }
        override fun observeSession(boardId: String, conversationId: String): Flow<BoardSessionEntity?> =
            tick.map { sessions[boardId to conversationId] }
        override suspend fun getSession(boardId: String, conversationId: String): BoardSessionEntity? = sessions[boardId to conversationId]
        override suspend fun insertSessionIfAbsent(session: BoardSessionEntity) {
            sessions.putIfAbsent(session.boardId to session.conversationId, session)
            tick.value++
        }
        override suspend fun setBase(boardId: String, conversationId: String, revisionId: String) {
            sessions[boardId to conversationId]?.let { sessions[boardId to conversationId] = it.copy(baseRevisionId = revisionId) }
            tick.value++
        }
        override suspend fun setSeenHead(boardId: String, conversationId: String, revisionId: String?) {
            sessions[boardId to conversationId]?.let { sessions[boardId to conversationId] = it.copy(seenHeadRevisionId = revisionId) }
            tick.value++
        }
    }
}
