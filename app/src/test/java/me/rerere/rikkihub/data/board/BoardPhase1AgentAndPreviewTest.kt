package me.rerere.rikkihub.data.board

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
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

class BoardPhase1AgentAndPreviewTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun assetsRoot(): File {
        val candidate = File("src/main/assets")
        if (candidate.isDirectory) return candidate
        val fromRepo = File("app/src/main/assets")
        assertTrue("Cannot locate app/src/main/assets", fromRepo.isDirectory)
        return fromRepo
    }

    private fun loadCatalog(): BoardPresetCatalog = runBlocking {
        BoardPresetRegistry(
            assetSource = FileBoardAssetSource(assetsRoot()),
            userRoot = tempFolder.newFolder("user-board"),
            modules = BoardModules.BUILTIN,
        ).ensureLoaded()
    }

    private suspend fun callTool(draft: BoardAgent.Draft, name: String, argsJson: String): String {
        val tool = draft.tools.firstOrNull { it.name == name }
            ?: error("Tool $name not registered (available: ${draft.tools.map { it.name }})")
        val parts = tool.execute(Json.parseToJsonElement(argsJson))
        return parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    }

    private fun makeRevision(
        id: String,
        snapshot: BoardSnapshot,
        source: String = BoardRevisionSource.AGENT.name,
        parentId: String? = null,
        note: String = "",
    ): BoardRevisionEntity = BoardRevisionEntity(
        id = id,
        boardId = "board-1",
        parentRevisionId = parentId,
        conversationId = "conv-1",
        anchorMessageId = null,
        source = source,
        panels = JsonInstant.encodeToString(kotlinx.serialization.builtins.ListSerializer(BoardPanel.serializer()), snapshot.panels),
        state = JsonInstant.encodeToString(JsonObject.serializer(), snapshot.state),
        theme = JsonInstant.encodeToString(JsonObject.serializer(), snapshot.theme),
        note = note,
        createdAt = 1L,
    )

    @Test
    fun `BoardAgent Draft semantic tools, userLocked guard, and agy bridge work atomically`() = runBlocking {
        val catalog = loadCatalog()
        val draft = BoardAgent.Draft(
            base = BoardSnapshot(),
            blobs = emptyMap(),
            catalog = catalog,
            assetSizes = mapOf("portrait.webp" to 24_576L),
            modules = BoardModules.BUILTIN,
        )

        // 1. Verify agy bridge exposes every semantic tool with rk__ prefix
        val exposed = AcpLocalBridge.buildExposedTools(nativeTools = AcpLocalBridge.nativeToolsToBridge(draft.tools))
        val bridgedNames = exposed.keys
        for (expected in listOf(
            "rk__board_get",
            "rk__board_apply",
            "rk__board_preset_list",
            "rk__board_preset_inspect",
            "rk__board_preset_apply",
            "rk__board_entity_upsert",
            "rk__board_relation_upsert",
            "rk__board_dock_configure",
            "rk__board_asset_list",
        )) {
            assertTrue("Missing bridged tool $expected in $bridgedNames", expected in bridgedNames)
        }
        val cheatSheet = AcpLocalBridge.buildToolCheatSheet(exposed)
        assertTrue(cheatSheet.contains("rk__board_preset_apply"))
        assertTrue(cheatSheet.contains("rk__board_entity_upsert"))

        // 2. Preset list & inspect (including alias resolution)
        val dockList = callTool(draft, "board_preset_list", """{"category":"dock"}""")
        assertTrue(dockList.contains("dock.metrics_bar"))
        val inspectedSkin = callTool(draft, "board_preset_inspect", """{"id":"skin.editorial_paper"}""")
        assertTrue(inspectedSkin.contains("skin.editorial_paper"))

        // 3. Asset list reports real assets & core-map-v1 icon catalog
        val assetOut = callTool(draft, "board_asset_list", """{"includeIcons":true}""")
        assertTrue(assetOut.contains("asset:portrait.webp"))
        assertTrue(assetOut.contains("core-map-v1"))
        assertTrue(assetOut.contains("unit_person"))

        // 4. Entity upsert normalizes kind aliases, resolves icons regardless of key order, warns on missing asset, blocks unsafe avatars
        val entOut = callTool(
            draft,
            "board_entity_upsert",
            """{"entities":[
              {"id":"npc:aria","name":"Aria","kind":"character","icon":"hero","avatar":"asset:portrait.webp"},
              {"id":"loc:harbor","name":"Harbor","icon":"nonexistent_ico","kind":"location","avatar":"asset:missing.webp"}
            ]}""",
        )
        assertTrue(entOut.contains("已写入 2"))
        assertTrue("Unknown icon should emit diagnostic", entOut.contains("UNKNOWN_ICON"))
        assertTrue("Missing asset should emit diagnostic", entOut.contains("MISSING_ASSET"))
        val entities = draft.currentSnapshot().state["_entities"]!!.jsonObject
        assertEquals("actor", entities["npc:aria"]!!.jsonObject["kind"]!!.jsonPrimitive.content)
        assertEquals("core-map-v1/unit_self", entities["npc:aria"]!!.jsonObject["icon"]!!.jsonPrimitive.content)
        // P2-2: icon before kind still falls back to location icon
        assertEquals("core-map-v1/place_pin", entities["loc:harbor"]!!.jsonObject["icon"]!!.jsonPrimitive.content)

        // P1-3: unsafe avatar schemes (file:, svg+xml) rejected
        val badAvatar = callTool(
            draft,
            "board_entity_upsert",
            """{"entities":[{"id":"npc:bad","name":"Bad","avatar":"data:image/svg+xml;base64,PHN2Zz48L3N2Zz4="}]}""",
        )
        assertTrue(badAvatar.startsWith("未应用："))

        // 5. Relation upsert warns when target entity is absent, preserves custom id, rejects __proto__
        val relOut = callTool(
            draft,
            "board_relation_upsert",
            """{"relations":[{"id":"rel_custom_1","from":"npc:aria","to":"npc:unknown","label":"ally"}]}""",
        )
        assertTrue(relOut.contains("MISSING_ENTITY"))
        // P2-3: updating matched relation without id keeps rel_custom_1
        callTool(
            draft,
            "board_relation_upsert",
            """{"relations":[{"from":"npc:aria","to":"npc:unknown","label":"ally","value":80}]}""",
        )
        val storedRel = draft.currentSnapshot().state["_relations"]!!.jsonArray.first().jsonObject
        assertEquals("rel_custom_1", storedRel["id"]!!.jsonPrimitive.content)
        assertEquals(80, storedRel["value"]!!.jsonPrimitive.content.toInt())
        val protoRel = callTool(
            draft,
            "board_relation_upsert",
            """{"relations":[{"from":"__proto__","to":"npc:aria","label":"bad"}]}""",
        )
        assertTrue(protoRel.startsWith("未应用："))

        // 6. Dock configure creates dock_main, clamps height, applies theme, and clears stale dockHash when updating (P1-1)
        callTool(
            draft,
            "board_apply",
            """{"ops":[{"op":"panel.add","id":"dock_main","title":"Old Dock","type":"component","content":{"type":"text","text":"old"},"dock":{"type":"chip","text":"stale"}}]}""",
        )
        assertNotNull(draft.currentSnapshot().panels.first { it.id == "dock_main" }.dockHash)
        val dockOut = callTool(
            draft,
            "board_dock_configure",
            """{"presetId":"dock.metrics_bar","style":"pill","height":999}""",
        )
        assertTrue(dockOut.contains("dock_main"))
        val dockPanel = draft.currentSnapshot().panels.first { it.id == "dock_main" }
        assertTrue(dockPanel.dockOnly)
        assertNull("Updating dock_main to dock.* preset must clear stale old dockHash", dockPanel.dockHash)
        assertEquals("dock.metrics_bar", dockPanel.presetId)
        assertEquals(BoardDockLayout.MAX_HEIGHT_DP, draft.currentSnapshot().theme["dockHeight"]!!.jsonPrimitive.content.toInt())

        // P1-3: reserved panel id __proto__ rejected by board_apply
        val protoPanel = callTool(
            draft,
            "board_apply",
            """{"ops":[{"op":"panel.add","id":"__proto__","title":"Bad","type":"component","content":{"type":"text","text":"x"}}]}""",
        )
        assertTrue(protoPanel.startsWith("未应用："))

        // 7. Apply skin preset switches theme.skinId without touching panels or state
        val skinOut = callTool(draft, "board_preset_apply", """{"presetId":"skin.editorial_paper"}""")
        assertTrue(skinOut.contains("skin.editorial_paper"))
        assertEquals("skin.editorial_paper", draft.currentSnapshot().theme["skinId"]!!.jsonPrimitive.content)
        assertTrue(draft.currentSnapshot().panels.any { it.id == "dock_main" })
        assertTrue(draft.currentSnapshot().state.containsKey("_entities"))

        // 8. board_get defaults to compact summary and supports scopes + panelIds
        val summary = callTool(draft, "board_get", """{}""")
        assertTrue(summary.contains("dock_main"))
        val entitiesOnly = callTool(draft, "board_get", """{"scope":"entities"}""")
        assertTrue(entitiesOnly.contains("npc:aria"))
        val panelBody = callTool(draft, "board_get", """{"panelIds":["dock_main"]}""")
        assertTrue(panelBody.contains("dock_main"))

        // 9. userLocked guard prevents agent from overwriting, replacing, moving, or removing locked panel
        val lockedBase = draft.currentSnapshot().let { snap ->
            snap.copy(panels = snap.panels.map { if (it.id == "dock_main") it.copy(userLocked = true) else it })
        }
        val lockedBlobs = draft.currentSnapshot().panels.associate { it.contentHash to draft.readBlob(it.contentHash).orEmpty() }
        val lockedDraft = BoardAgent.Draft(lockedBase, lockedBlobs, catalog, emptyMap(), BoardModules.BUILTIN)
        val blockedSet = callTool(lockedDraft, "board_apply", """{"ops":[{"op":"panel.set","id":"dock_main","title":"Hacked","userLocked":false}]}""")
        assertTrue(blockedSet.startsWith("未应用："))
        assertTrue(blockedSet.contains("userLocked"))
        val blockedDel = callTool(lockedDraft, "board_apply", """{"ops":[{"op":"panel.remove","id":"dock_main"}]}""")
        assertTrue(blockedDel.startsWith("未应用："))
        // Updating state on a board with locked panels is still allowed!
        val okState = callTool(lockedDraft, "board_apply", """{"ops":[{"op":"state.merge","value":{"turn":2}}]}""")
        assertTrue(okState.contains("已应用 1"))

        // 10. Prompt prefix & compatibility checks
        val agySystem = BoardPrompt.workerSystem("guide body", BoardSettings(), toolPrefix = "rk__", texts = zhTexts)
        assertTrue(agySystem.contains("你受看板总管委派"))
        assertTrue(agySystem.contains("rk__board_preset_apply"))
        val emptyTask = BoardPrompt.workerTask("建一个角色面板", BoardSnapshot(), emptyMap(), emptyList())
        assertTrue(emptyTask.contains("（还没有面板）"))
        assertTrue(emptyTask.contains("<task>\n建一个角色面板\n</task>"))
    }

    @Test
    fun `BoardStateFilter strips hidden fields, hidden entities, linked relations, and markers identically for viewer and model`() {
        val rawState = Json.parseToJsonElement(
            """{
              "hp": 90,
              "secret": "top secret",
              "hiddenPrompt": "do not reveal",
              "_entities": {
                "npc:ally": {"id":"npc:ally","name":"Ally","hidden":"secret past","redactedMask":true,"presentIds":["npc:ally","npc:spy"]},
                "npc:spy": {"id":"npc:spy","name":"Spy","hiddenEntity":true}
              },
              "_relations": [
                {"from":"npc:ally","to":"npc:spy","label":"stalked by"},
                {"from":"npc:ally","to":"npc:ally","label":"self"}
              ],
              "markers": [
                {"id":"m1","label":"Camp","x":20,"y":20,"entityId":"npc:ally"},
                {"id":"m2","label":"Ambush","x":80,"y":80,"entityId":"npc:spy"},
                {"id":"m3","label":"Trap","x":50,"y":50,"hidden":true}
              ],
              "routes": [
                {"from":"m1","to":"m2","label":"secret trail"},
                {"from":"m1","to":"m3","label":"trap trail"}
              ]
            }"""
        ).jsonObject

        // Model mode (revealHidden=false, emitRedactedFlags=false)
        val forModel = BoardStateFilter.filterForViewer(rawState, revealHidden = false, emitRedactedFlags = false)
        assertTrue(forModel.filteredCount >= 5)
        assertNull(forModel.state["secret"])
        assertNull(forModel.state["hiddenPrompt"])
        val ents = forModel.state["_entities"]!!.jsonObject
        assertTrue("npc:ally" in ents)
        assertFalse("npc:spy" in ents)
        val ally = ents["npc:ally"]!!.jsonObject
        assertNull(ally["hidden"])
        assertNull("Model output must NOT receive _redacted UI flag", ally["_redacted"])
        assertEquals(listOf("npc:ally"), ally["presentIds"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(1, forModel.state["_relations"]!!.jsonArray.size)
        assertEquals(1, forModel.state["markers"]!!.jsonArray.size)
        assertTrue("Routes referencing hidden markers must be stripped", forModel.state["routes"]!!.jsonArray.isEmpty())

        // WebView mode (revealHidden=false, emitRedactedFlags=true)
        val forWeb = BoardStateFilter.filterForViewer(rawState, revealHidden = false, emitRedactedFlags = true)
        assertEquals(JsonPrimitive(true), forWeb.state["_entities"]!!.jsonObject["npc:ally"]!!.jsonObject["_redacted"])

        // GM mode (revealHidden=true) preserves everything
        val forGm = BoardStateFilter.filterForViewer(rawState, revealHidden = true, emitRedactedFlags = true)
        assertEquals(0, forGm.filteredCount)
        assertEquals(rawState, forGm.state)
    }

}

private val zhTexts = PromptTexts.of(PromptRegistry.data.builtins.getValue(PromptRegistry.ORIGINAL_ZH), PromptRegistry.data, "user")
