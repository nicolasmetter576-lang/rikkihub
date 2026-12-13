package me.rerere.rikkihub.data.board

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.dice.DiceRecord
import me.rerere.rikkihub.data.ai.dice.DiceResult
import me.rerere.rikkihub.data.board.modules.AmbientModule
import me.rerere.rikkihub.data.board.modules.ArtifactModule
import me.rerere.rikkihub.data.board.modules.BuiltinStatusModule
import me.rerere.rikkihub.data.board.modules.ClockModule
import me.rerere.rikkihub.data.board.modules.CorkboardModule
import me.rerere.rikkihub.data.board.modules.GraphModule
import me.rerere.rikkihub.data.board.modules.MessengerModule
import me.rerere.rikkihub.data.board.modules.TabletopModule
import me.rerere.rikkihub.data.model.DicePosition
import me.rerere.rikkihub.ui.pages.chat.board.compileAdvanceTurnOp
import me.rerere.rikkihub.ui.pages.chat.board.compilePatchItemOp
import me.rerere.rikkihub.ui.pages.chat.board.filterLocalForViewer
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale

class BoardPhase4AModulesTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun obj(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

    private fun assetsRoot(): File {
        val candidate = File("src/main/assets")
        if (candidate.isDirectory) return candidate
        val fromRepo = File("app/src/main/assets")
        assertTrue("Cannot locate app/src/main/assets from ${File(".").absolutePath}", fromRepo.isDirectory)
        return fromRepo
    }

    private fun loadCatalog(): BoardPresetCatalog = runBlocking {
        BoardPresetRegistry(
            assetSource = FileBoardAssetSource(assetsRoot()),
            userRoot = tempFolder.newFolder("user-board-${System.nanoTime()}"),
            modules = BoardModules.BUILTIN,
        ).ensureLoaded()
    }

    private fun validationCtx(
        snapshot: BoardSnapshot = BoardSnapshot(),
        availableAssets: Set<String> = emptySet(),
        availableIcons: Map<String, Set<String>> = emptyMap(),
    ) = BoardValidationContext(
        snapshot = snapshot,
        availableAssets = availableAssets,
        availableIcons = availableIcons,
        registeredComponentTypes = BoardCoreTypes.allDeclarative(BoardModules.BUILTIN),
    )

    private fun walkNodes(el: JsonElement, visit: (JsonObject) -> Unit) {
        when (el) {
            is JsonArray -> el.forEach { walkNodes(it, visit) }
            is JsonObject -> {
                if ((el["type"] as? JsonPrimitive)?.isString == true) {
                    visit(el)
                }
                el.values.forEach { child ->
                    if (child is JsonObject || child is JsonArray) {
                        walkNodes(child, visit)
                    }
                }
            }
            else -> Unit
        }
    }

    private fun userWithDice(text: String, results: List<DiceResult>, isSynthetic: Boolean = false, isCheckpoint: Boolean = false): UIMessage {
        val base = UIMessage.user(text).copy(isSynthetic = isSynthetic, isContextCheckpoint = isCheckpoint)
        return if (results.isEmpty()) base else base.copy(parts = DiceRecord.attach(base.parts, results))
    }

    // ==================== 1. Built-in 11 modules registry invariants ====================

    @Test
    fun `BoardModules BUILTIN registers 11 modules with unique IDs, disjoint componentTypes, and empty presetAssetDirs for Phase 4A modules`() {
        val modules = BoardModules.BUILTIN
        assertEquals("Expected 11 built-in modules", 11, modules.size)
        assertEquals(4, BoardPackEnvelope.CURRENT_RUNTIME_VERSION)

        val ids = modules.map { it.id }
        assertEquals("Module IDs must be unique", ids.size, ids.toSet().size)

        val seenTypes = mutableMapOf<String, String>()
        for (mod in modules) {
            for (type in mod.componentTypes) {
                val prev = seenTypes.put(type, mod.id)
                assertNull("Component type '$type' owned by both $prev and ${mod.id}", prev)
            }
        }

        // P1-2: BuiltinStatusModule owns slots only; ClockModule exclusively owns clock
        assertEquals(setOf("slots"), BuiltinStatusModule.componentTypes)
        assertEquals(setOf("clock"), ClockModule.componentTypes)

        // P1-3: All 7 Phase 4A modules declare empty presetAssetDirs to prevent double-scanning
        val phase4AModules = listOf(
            ArtifactModule,
            ClockModule,
            GraphModule,
            MessengerModule,
            CorkboardModule,
            TabletopModule,
            AmbientModule,
        )
        for (mod in phase4AModules) {
            assertTrue("${mod.id} must be in BoardModules.BUILTIN", mod in modules)
            assertEquals("${mod.id}.presetAssetDirs must be empty", emptyList<String>(), mod.presetAssetDirs)
        }
        assertEquals(setOf("artifact"), ArtifactModule.componentTypes)
        assertEquals(setOf("graph"), GraphModule.componentTypes)
        assertEquals(setOf("messenger"), MessengerModule.componentTypes)
        assertEquals(setOf("corkboard"), CorkboardModule.componentTypes)
        assertEquals(setOf("radar", "initiative", "dice_log"), TabletopModule.componentTypes)
        assertEquals(setOf("ambient"), AmbientModule.componentTypes)
    }

    // ==================== 2. Module validateNode diagnostics ====================

    @Test
    fun `ArtifactModule validateNode checks variants, deprecated redacted field, and missing assets`() {
        val ctxWithPhoto = validationCtx(availableAssets = setOf("clue.webp"))
        for (variant in listOf("ticket", "polaroid", "dossier", "clipping", "letter", "evidence_bag")) {
            val diags = ArtifactModule.validateNode(
                obj("""{"type":"artifact","variant":"$variant","image":"asset:clue.webp"}"""),
                ctxWithPhoto,
            )
            assertTrue("Expected zero diagnostics for variant $variant: $diags", diags.isEmpty())
        }

        // Template placeholders are allowed without false positives
        assertTrue(
            ArtifactModule.validateNode(
                obj("""{"type":"artifact","variant":"{{item.variant}}","image":"asset:{{item.img}}"}"""),
                validationCtx(),
            ).isEmpty()
        )

        // Invalid variant (string & non-string), deprecated redacted (P0-1), missing asset
        val badDiags = ArtifactModule.validateNode(
            obj("""{"type":"artifact","variant":"scroll","redacted":["secret"],"image":"asset:missing.png"}"""),
            ctxWithPhoto,
        )
        val codes = badDiags.map { it.code }.toSet()
        assertTrue("Expected INVALID_ARTIFACT_VARIANT in $codes", "INVALID_ARTIFACT_VARIANT" in codes)
        assertTrue("Expected DEPRECATED_ARTIFACT_REDACTED in $codes", "DEPRECATED_ARTIFACT_REDACTED" in codes)
        assertTrue("Expected MISSING_ASSET in $codes", "MISSING_ASSET" in codes)

        val nonStringVariant = ArtifactModule.validateNode(obj("""{"type":"artifact","variant":123}"""), ctxWithPhoto)
        assertEquals(listOf("INVALID_ARTIFACT_VARIANT"), nonStringVariant.map { it.code })
    }

    @Test
    fun `ClockModule validateNode checks segments and interactive bind requirement`() {
        val ctx = validationCtx()
        for (seg in listOf(4, 6, 8, 12)) {
            assertTrue(
                ClockModule.validateNode(obj("""{"type":"clock","segments":$seg,"interactive":true,"bind":"clocks.alarm"}"""), ctx).isEmpty()
            )
        }
        // Readonly clock without bind or with template segments is valid
        assertTrue(ClockModule.validateNode(obj("""{"type":"clock","segments":"{{item.segments}}","value":2}"""), ctx).isEmpty())

        // Invalid segments & interactive without bind
        val diags = ClockModule.validateNode(obj("""{"type":"clock","segments":5,"interactive":true}"""), ctx)
        assertEquals(setOf("INVALID_CLOCK_SEGMENTS", "CLOCK_INTERACTIVE_WITHOUT_BIND"), diags.map { it.code }.toSet())

        val nonPrimSeg = ClockModule.validateNode(obj("""{"type":"clock","segments":[4]}"""), ctx)
        assertEquals(listOf("INVALID_CLOCK_SEGMENTS"), nonPrimSeg.map { it.code })
    }

    @Test
    fun `GraphModule validateNode checks layout and maxNodes bounds`() {
        val ctx = validationCtx()
        assertTrue(GraphModule.validateNode(obj("""{"type":"graph","layout":"ring","maxNodes":12}"""), ctx).isEmpty())
        assertTrue(GraphModule.validateNode(obj("""{"type":"graph","layout":"faction","maxNodes":18}"""), ctx).isEmpty())
        assertTrue(GraphModule.validateNode(obj("""{"type":"graph","layout":"{{mode}}","maxNodes":"{{limit}}"}"""), ctx).isEmpty())

        val badLow = GraphModule.validateNode(obj("""{"type":"graph","layout":"tree","maxNodes":1}"""), ctx)
        assertEquals(setOf("GRAPH_INVALID_LAYOUT", "GRAPH_INVALID_MAX_NODES"), badLow.map { it.code }.toSet())

        val badHigh = GraphModule.validateNode(obj("""{"type":"graph","maxNodes":19}"""), ctx)
        assertEquals(listOf("GRAPH_INVALID_MAX_NODES"), badHigh.map { it.code })
    }

    @Test
    fun `MessengerModule validateNode checks chat, terminal, and radio styles`() {
        val ctx = validationCtx()
        for (st in listOf("chat", "terminal", "radio")) {
            assertTrue(MessengerModule.validateNode(obj("""{"type":"messenger","style":"$st"}"""), ctx).isEmpty())
            assertTrue(MessengerModule.validateNode(obj("""{"type":"messenger","variant":"$st"}"""), ctx).isEmpty())
        }
        assertTrue(MessengerModule.validateNode(obj("""{"type":"messenger","style":"{{commStyle}}"}"""), ctx).isEmpty())

        val bad = MessengerModule.validateNode(obj("""{"type":"messenger","style":"fax","variant":42}"""), ctx)
        assertEquals(2, bad.size)
        assertTrue(bad.all { it.code == "INVALID_MESSENGER_STYLE" })
    }

    @Test
    fun `CorkboardModule validateNode checks notes source and link tones`() {
        val ctx = validationCtx()
        assertTrue(
            CorkboardModule.validateNode(
                obj("""{"type":"corkboard","notesBind":"clues.notes","links":[{"from":"a","to":"b","tone":"red"},{"from":"b","to":"c","tone":"blue"},{"from":"c","to":"a","tone":"yellow"}]}"""),
                ctx,
            ).isEmpty()
        )
        assertTrue(
            CorkboardModule.validateNode(obj("""{"type":"corkboard","notes":[]}"""), ctx).isEmpty()
        )

        val bad = CorkboardModule.validateNode(
            obj("""{"type":"corkboard","links":[{"from":"a","to":"b","tone":"purple"}]}"""),
            ctx,
        )
        assertEquals(setOf("MISSING_CORKBOARD_NOTES", "CORKBOARD_INVALID_LINK_TONE"), bad.map { it.code }.toSet())
    }

    @Test
    fun `TabletopModule validateNode checks radar, initiative, and dice_log nodes`() {
        val ctx = validationCtx()

        // radar
        assertTrue(
            TabletopModule.validateNode(
                obj("""{"type":"radar","axes":[{"label":"A","value":1},{"label":"B","value":2},{"label":"C","value":3}],"max":20}"""),
                ctx,
            ).isEmpty()
        )
        val badRadarLow = TabletopModule.validateNode(
            obj("""{"type":"radar","axes":[{"label":"A","value":1},{"label":"B","value":2}],"max":0}"""),
            ctx,
        )
        assertEquals(setOf("INVALID_RADAR_AXES", "INVALID_RADAR_MAX"), badRadarLow.map { it.code }.toSet())
        val nineAxes = (1..9).joinToString(",") { """{"label":"A$it","value":$it}""" }
        val badRadarHigh = TabletopModule.validateNode(obj("""{"type":"radar","axes":[$nineAxes],"max":-5}"""), ctx)
        assertEquals(setOf("INVALID_RADAR_AXES", "INVALID_RADAR_MAX"), badRadarHigh.map { it.code }.toSet())

        // initiative
        assertTrue(TabletopModule.validateNode(obj("""{"type":"initiative","entriesBind":"combat.order"}"""), ctx).isEmpty())
        assertTrue(TabletopModule.validateNode(obj("""{"type":"initiative","entries":[]}"""), ctx).isEmpty())
        val badInit = TabletopModule.validateNode(obj("""{"type":"initiative","activeBind":"combat.active"}"""), ctx)
        assertEquals(listOf("MISSING_INITIATIVE_ENTRIES"), badInit.map { it.code })

        // dice_log
        for (src in listOf("conversation", "state", "both")) {
            assertTrue(TabletopModule.validateNode(obj("""{"type":"dice_log","limit":8,"source":"$src"}"""), ctx).isEmpty())
        }
        val badDice = TabletopModule.validateNode(obj("""{"type":"dice_log","limit":0,"source":"external"}"""), ctx)
        assertEquals(setOf("INVALID_DICE_LOG_LIMIT", "INVALID_DICE_LOG_SOURCE"), badDice.map { it.code }.toSet())
    }

    @Test
    fun `AmbientModule validateNode checks effect, intensity range, and safe CSS color`() {
        val ctx = validationCtx()
        for (eff in listOf("rain", "snow", "embers", "scanline", "dust", "vignette", "none")) {
            assertTrue(
                AmbientModule.validateNode(obj("""{"type":"ambient","effect":"$eff","intensity":0.6,"color":"var(--rk-accent)"}"""), ctx).isEmpty()
            )
        }
        assertTrue(
            AmbientModule.validateNode(obj("""{"type":"ambient","effect":"{{weather}}","intensity":"{{amt}}","color":"{{col}}"}"""), ctx).isEmpty()
        )

        val bad = AmbientModule.validateNode(
            obj("""{"type":"ambient","effect":"lightning","intensity":1.5,"color":"url(https://evil.example/bg.png)"}"""),
            ctx,
        )
        assertEquals(
            setOf("UNSUPPORTED_AMBIENT_EFFECT", "INVALID_AMBIENT_INTENSITY", "UNSAFE_AMBIENT_COLOR"),
            bad.map { it.code }.toSet(),
        )

        val negIntensity = AmbientModule.validateNode(obj("""{"type":"ambient","effect":"rain","intensity":-0.1}"""), ctx)
        assertEquals(listOf("INVALID_AMBIENT_INTENSITY"), negIntensity.map { it.code })
    }

    // ==================== 3. All 35 built-in presets full-tree validation (P1-3) ====================

    @Test
    fun `all 35 built-in presets compile in zh and en with zero scripts and zero validateNode diagnostics across template and dockFallback`() {
        val catalog = loadCatalog()
        assertEquals("Expected 35 built-in presets", 35, catalog.presets.size)

        val moduleIds = BoardModules.BUILTIN.map { it.id }.toSet()
        val expectedNewPresets = setOf(
            "card.artifact_showcase",
            "card.progress_clocks",
            "card.relation_graph",
            "card.comm_messenger",
            "card.clue_corkboard",
            "card.stat_radar",
            "card.turn_tracker",
            "tray.memo_outline",
        )
        for (id in expectedNewPresets) {
            assertTrue("Missing Phase 4A preset $id", id in catalog.presets)
        }

        val sampleRequiredValues = mapOf(
            "entityId" to JsonPrimitive("npc:aria"),
            "anchorEntityId" to JsonPrimitive("npc:aria"),
            "focusEntityId" to JsonPrimitive("npc:aria"),
            "slotId" to JsonPrimitive("slot_scene_1"),
            "src" to JsonPrimitive("asset:sample.webp"),
        )
        val valCtx = validationCtx(
            availableAssets = setOf("sample.webp"),
            availableIcons = catalog.availableIconIds,
        )

        for ((id, reg) in catalog.presets) {
            assertFalse("Preset $id must have containsCustomScript == false", reg.containsCustomScript)
            val rawParams = buildJsonObject {
                reg.spec.params.forEach { (k, spec) ->
                    if (spec.required && spec.default == null) {
                        put(k, sampleRequiredValues[k] ?: JsonPrimitive("sample_$k"))
                    }
                }
            }
            for (locale in listOf(Locale.SIMPLIFIED_CHINESE, Locale.ENGLISH)) {
                val compiled = BoardPresetCompiler.compile(reg.spec, rawParams, moduleIds, locale)
                assertEquals("Preset $id ($locale) must compile to COMPONENT", BoardPanelType.COMPONENT, compiled.panelType)

                val bodyTree = Json.parseToJsonElement(compiled.content)
                val bodyDiags = mutableListOf<BoardDiagnostic>()
                walkNodes(bodyTree) { nodeObj ->
                    bodyDiags += BoardModules.BUILTIN.flatMap { it.validateNode(nodeObj, valCtx) }
                }
                assertEquals("Preset $id ($locale) template diagnostics must be empty", emptyList<BoardDiagnostic>(), bodyDiags)

                compiled.dock?.takeIf { it.isNotBlank() }?.let { dockRaw ->
                    val dockTree = Json.parseToJsonElement(dockRaw)
                    val dockDiags = mutableListOf<BoardDiagnostic>()
                    walkNodes(dockTree) { nodeObj ->
                        dockDiags += BoardModules.BUILTIN.flatMap { it.validateNode(nodeObj, valCtx) }
                    }
                    assertEquals("Preset $id ($locale) dockFallback diagnostics must be empty", emptyList<BoardDiagnostic>(), dockDiags)
                }
            }
        }
    }

    // ==================== 4. BoardPackCodec.requiredRuntimeVersion (P1-1) ====================

    @Test
    fun `BoardPackCodec requiredRuntimeVersion stratifies v2, v3, and v4 across presets, theme ambient, and post-replace blueprints`() {
        val catalog = loadCatalog()

        // v2: plain readonly clock & tray.memo_outline
        val countdown = catalog.presets.getValue("dock.countdown_watch").spec
        assertEquals(2, BoardPackCodec.requiredRuntimeVersion(presets = listOf(countdown)))
        val memoOutline = catalog.presets.getValue("tray.memo_outline").spec
        assertEquals(2, BoardPackCodec.requiredRuntimeVersion(presets = listOf(memoOutline)))
        assertEquals(
            2,
            BoardPackCodec.requiredRuntimeVersion(
                extraContents = listOf("""{"type":"clock","segments":6,"value":2,"thresholds":{"warn":4,"danger":5}}""")
            ),
        )
        // themeDefaults.ambient = "none" stays v2
        val ambientNonePreset = BoardPresetSpec(
            id = "card.ambient_none",
            category = "card",
            name = "None",
            themeDefaults = obj("""{"ambient":"none"}"""),
            template = obj("""{"type":"text","text":"ok"}"""),
        )
        assertEquals(2, BoardPackCodec.requiredRuntimeVersion(presets = listOf(ambientNonePreset)))

        // v3: Phase 3 map features (free grid, fog, vectors, terrainLocked)
        val freeMap = catalog.presets.getValue("map.free_canvas").spec
        assertEquals(3, BoardPackCodec.requiredRuntimeVersion(presets = listOf(freeMap)))
        assertEquals(
            3,
            BoardPackCodec.requiredRuntimeVersion(
                extraContents = listOf("""{"type":"map","version":2,"terrainLocked":true,"layers":[{"id":"1F","cols":4,"rows":4}]}""")
            ),
        )
        assertEquals(
            3,
            BoardPackCodec.requiredRuntimeVersion(
                extraContents = listOf("""{"type":"map","version":2,"layers":[{"id":"1F","cols":4,"rows":4,"fog":{"enabled":true}}]}""")
            ),
        )

        // v4: all Phase 4A node types
        for (nodeType in listOf("artifact", "graph", "messenger", "corkboard", "radar", "initiative", "dice_log", "ambient")) {
            assertEquals(
                "Node type $nodeType must require runtime v4",
                4,
                BoardPackCodec.requiredRuntimeVersion(extraContents = listOf("""{"type":"$nodeType"}""")),
            )
        }

        // v4: interactive clock & showControls clock
        assertEquals(
            4,
            BoardPackCodec.requiredRuntimeVersion(extraContents = listOf("""{"type":"clock","bind":"c","interactive":true}""")),
        )
        assertEquals(
            4,
            BoardPackCodec.requiredRuntimeVersion(extraContents = listOf("""{"type":"clock","bind":"c","showControls":true}""")),
        )

        // v4: themeDefaults.ambient (string & object)
        val ambientStrPreset = BoardPresetSpec(
            id = "card.amb_str",
            category = "card",
            name = "Rain",
            themeDefaults = obj("""{"ambient":"rain"}"""),
            template = obj("""{"type":"text","text":"ok"}"""),
        )
        assertEquals(4, BoardPackCodec.requiredRuntimeVersion(presets = listOf(ambientStrPreset)))
        val ambientObjPreset = BoardPresetSpec(
            id = "card.amb_obj",
            category = "card",
            name = "Snow",
            themeDefaults = obj("""{"ambient":{"effect":"snow","intensity":0.5}}"""),
            template = obj("""{"type":"text","text":"ok"}"""),
        )
        assertEquals(4, BoardPackCodec.requiredRuntimeVersion(presets = listOf(ambientObjPreset)))

        // v4: blueprint theme.set & theme.merge ambient
        val bpThemeSet = BoardBlueprintSpec(
            id = "blueprint.amb_set",
            name = "Amb Set",
            ops = Json.parseToJsonElement("""[{"op":"theme.set","value":{"ambient":"embers"}}]""").jsonArray,
        )
        assertEquals(4, BoardPackCodec.requiredRuntimeVersion(blueprints = listOf(bpThemeSet)))

        val bpThemeMerge = BoardBlueprintSpec(
            id = "blueprint.amb_merge",
            name = "Amb Merge",
            ops = Json.parseToJsonElement("""[{"op":"theme.merge","value":{"ambient":{"effect":"scanline"}}}]""").jsonArray,
        )
        assertEquals(4, BoardPackCodec.requiredRuntimeVersion(blueprints = listOf(bpThemeMerge)))

        // v4: post-panel.replace Phase 4A injection (P1-1)
        val bpPostReplace = BoardBlueprintSpec(
            id = "blueprint.post_replace_4a",
            name = "Post Replace 4A",
            ops = Json.parseToJsonElement(
                """[
                  {"op":"panel.add","id":"p1","title":"P1","type":"component","content":"{\"type\":\"text\",\"text\":\"ok\"}"},
                  {"op":"panel.replace","id":"p1","old":"\"type\":\"text\"","new":"\"type\":\"artifact\""}
                ]"""
            ).jsonArray,
        )
        assertEquals(4, BoardPackCodec.requiredRuntimeVersion(blueprints = listOf(bpPostReplace)))
    }

    // ==================== 5. BoardDiceBridge (P1-4) ====================

    @Test
    fun `BoardDiceBridge extracts multi-turn rolls in reverse order, ignores synthetic and checkpoint messages, keeps unique entryId, strips text, and only reports latest turn`() {
        val d1Turn1 = DiceResult(
            id = "die-scout",
            name = "侦查",
            tag = "scout",
            position = DicePosition.USER_BOTTOM,
            roll = "1d100",
            value = 18,
            faces = listOf(18),
            label = "困难成功",
            text = "SECRET_GM_PROMPT_DO_NOT_LEAK_1",
        )
        val d2Turn1 = DiceResult(
            id = "die-dmg",
            name = "伤害",
            tag = "dmg",
            position = DicePosition.SYSTEM_END,
            roll = "2d6+3",
            value = 12,
            faces = listOf(4, 5),
            label = "命中",
            text = "SECRET_GM_PROMPT_DO_NOT_LEAK_2",
        )
        val d1Turn3 = DiceResult(
            id = "die-scout", // Same die ID in a later turn!
            name = "侦查",
            tag = "scout",
            position = DicePosition.USER_BOTTOM,
            roll = "1d100",
            value = 97,
            faces = listOf(97),
            label = "大失败",
            text = "SECRET_GM_PROMPT_DO_NOT_LEAK_3",
        )

        val u1 = userWithDice("turn 1", listOf(d1Turn1, d2Turn1))
        val a1 = UIMessage.assistant("reply 1")
        val synUser = userWithDice("synthetic", listOf(d1Turn1), isSynthetic = true)
        val ckptUser = userWithDice("checkpoint", listOf(d1Turn1), isCheckpoint = true)
        val u2 = userWithDice("turn 2 no dice", emptyList())
        val u3 = userWithDice("turn 3", listOf(d1Turn3))

        val msgs = listOf(u1, a1, synUser, ckptUser, u2, u3)
        val extracted = BoardDiceBridge.extractRecentRolls(msgs)
        assertEquals(3, extracted.size)

        // Reverse order: turn 3 first, then turn 1's two rolls
        val first = extracted[0].jsonObject
        val second = extracted[1].jsonObject
        val third = extracted[2].jsonObject

        assertEquals("${u3.id}:die-scout", first["entryId"]!!.jsonPrimitive.content)
        assertEquals(3, first["turn"]!!.jsonPrimitive.int)
        assertEquals(97, first["value"]!!.jsonPrimitive.int)

        assertEquals("${u1.id}:die-scout", second["entryId"]!!.jsonPrimitive.content)
        assertEquals(1, second["turn"]!!.jsonPrimitive.int)
        assertNotEquals("Same die across turns must have unique entryId", first["entryId"], second["entryId"])

        assertEquals("${u1.id}:die-dmg", third["entryId"]!!.jsonPrimitive.content)
        assertEquals(listOf(4, 5), third["faces"]!!.jsonArray.map { it.jsonPrimitive.int })

        // Never expose DiceResult.text anywhere in payload
        val serialized = extracted.toString()
        assertFalse("DiceResult.text must never be exposed", serialized.contains("SECRET_GM_PROMPT"))
        for (entry in extracted) {
            assertNull("Entry must not contain 'text' key", entry.jsonObject["text"])
        }

        // turnSummary formats a user turn's dice
        val summaryOnTurn3 = BoardDiceBridge.turnSummary(msgs.last { it.role == MessageRole.USER && !it.isSynthetic })
        assertNotNull(summaryOnTurn3)
        assertTrue(summaryOnTurn3!!.contains("本轮冻结骰子结果："))
        assertTrue(summaryOnTurn3.contains("侦查（1d100）=97（大失败）"))
        assertFalse(summaryOnTurn3.contains("SECRET_GM_PROMPT"))

        assertNull("a turn without dice has no summary", BoardDiceBridge.turnSummary(userWithDice("turn 4 no dice", emptyList())))
    }

    // ==================== 6. BoardSettings.ambientEnabled compat ====================

    @Test
    fun `BoardSettings ambientEnabled defaults to true for legacy JSON and roundtrips false`() {
        val legacyEmpty = JsonInstant.decodeFromString(BoardSettings.serializer(), "{}")
        assertTrue("Legacy empty JSON must default ambientEnabled to true", legacyEmpty.ambientEnabled)

        val legacyFields = JsonInstant.decodeFromString(
            BoardSettings.serializer(),
            """{"dockEnabled":true,"revealHidden":false,"injectSpatialDigest":false}""",
        )
        assertTrue("Legacy JSON missing ambientEnabled must default to true", legacyFields.ambientEnabled)

        val disabled = BoardSettings(ambientEnabled = false)
        val encoded = JsonInstant.encodeToString(BoardSettings.serializer(), disabled)
        val decoded = JsonInstant.decodeFromString(BoardSettings.serializer(), encoded)
        assertFalse("ambientEnabled=false must roundtrip", decoded.ambientEnabled)
    }

    // ==================== 7. compilePatchItemOp, compileAdvanceTurnOp, filterLocalForViewer ====================

    @Test
    fun `compilePatchItemOp atomically updates matching row without harming hidden siblings and rejects bad ids or keys`() {
        val state = obj(
            """{
              "clocks": [
                {"id": "c1", "label": "Alert", "value": 2, "max": 6},
                {"id": "c_secret", "label": "Ambush", "value": 5, "max": 6, "hidden": true},
                {"id": "dup", "label": "Dup1", "value": 1},
                {"id": "dup", "label": "Dup2", "value": 2}
              ]
            }"""
        )

        // Valid single-field update preserves hidden sibling row intact
        val op = compilePatchItemOp(state, "clocks", "c1", "value", JsonPrimitive(3))
        assertNotNull(op)
        val merged = BoardSnapshot(state = state).apply(listOf(op!!)) { error("unused") }.snapshot.state
        val clocks = merged["clocks"]!!.jsonArray
        assertEquals(4, clocks.size)
        assertEquals(3, clocks[0].jsonObject["value"]!!.jsonPrimitive.int)
        assertEquals("Ambush", clocks[1].jsonObject["label"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive(true), clocks[1].jsonObject["hidden"])

        // No-op when value unchanged
        assertNull(compilePatchItemOp(state, "clocks", "c1", "value", JsonPrimitive(2)))

        // Missing or duplicate ID rejected
        assertNull(compilePatchItemOp(state, "clocks", "nonexistent", "value", JsonPrimitive(4)))
        assertNull(compilePatchItemOp(state, "clocks", "dup", "value", JsonPrimitive(4)))

        // Reserved & secret keys rejected
        for (forbidden in listOf("", "id", "_internal", "__proto__", "constructor", "prototype", "secret", "hidden", "hiddenPrompt", "hiddenEntity", "hiddenItem", "hiddenOnly")) {
            assertNull("Field '$forbidden' must be rejected", compilePatchItemOp(state, "clocks", "c1", forbidden, JsonPrimitive(1)))
        }
        // Reserved path segment rejected
        assertNull(compilePatchItemOp(state, "_entities.c1", "c1", "value", JsonPrimitive(1)))
    }

    @Test
    fun `compileAdvanceTurnOp handles index and string ID, skips hidden rows in player view, and increments or clamps round on wrap`() {
        val stateByIndex = obj(
            """{
              "combat": {
                "order": [
                  {"id": "a1", "name": "Hero"},
                  {"id": "a_hid", "name": "Assassin", "hidden": true},
                  {"id": "a2", "name": "Mage"},
                  {"id": "a_hid2", "name": "Watcher", "hiddenEntity": true}
                ],
                "active": 0,
                "round": 1
              }
            }"""
        )

        // Player view: 0 -> skips hidden index 1 -> lands on index 2 (no wrap, round untouched)
        val step1 = compileAdvanceTurnOp(stateByIndex, "combat.order", "combat.active", "combat.round", delta = 1, revealHidden = false)
        assertNotNull(step1)
        val after1 = BoardSnapshot(state = stateByIndex).apply(listOf(step1!!)) { error("unused") }.snapshot.state
        assertEquals(2, after1["combat"]!!.jsonObject["active"]!!.jsonPrimitive.int)
        assertEquals(1, after1["combat"]!!.jsonObject["round"]!!.jsonPrimitive.int)

        // Player view wrap forward: 2 -> skips hidden index 3 -> wraps to 0 and increments round to 2
        val step2 = compileAdvanceTurnOp(after1, "combat.order", "combat.active", "combat.round", delta = 1, revealHidden = false)
        assertNotNull(step2)
        val after2 = BoardSnapshot(state = after1).apply(listOf(step2!!)) { error("unused") }.snapshot.state
        assertEquals(0, after2["combat"]!!.jsonObject["active"]!!.jsonPrimitive.int)
        assertEquals(2, after2["combat"]!!.jsonObject["round"]!!.jsonPrimitive.int)

        // Backward wrap from round 1 clamps round to 1
        val backFrom1 = compileAdvanceTurnOp(stateByIndex, "combat.order", "combat.active", "combat.round", delta = -1, revealHidden = false)
        val afterBack1 = BoardSnapshot(state = stateByIndex).apply(listOf(backFrom1!!)) { error("unused") }.snapshot.state
        assertEquals(2, afterBack1["combat"]!!.jsonObject["active"]!!.jsonPrimitive.int)
        assertEquals(1, afterBack1["combat"]!!.jsonObject["round"]!!.jsonPrimitive.int)

        // GM view includes hidden rows: 0 -> 1
        val gmStep = compileAdvanceTurnOp(stateByIndex, "combat.order", "combat.active", "combat.round", delta = 1, revealHidden = true)
        val afterGm = BoardSnapshot(state = stateByIndex).apply(listOf(gmStep!!)) { error("unused") }.snapshot.state
        assertEquals(1, afterGm["combat"]!!.jsonObject["active"]!!.jsonPrimitive.int)

        // String ID active pointer with wrap
        val stateById = obj(
            """{
              "combat": {
                "order": [
                  {"id": "hero", "name": "Hero"},
                  {"id": "spy", "name": "Spy", "hiddenOnly": true},
                  {"id": "mage", "name": "Mage"}
                ],
                "active": "hero",
                "round": 2
              }
            }"""
        )
        val idStep1 = compileAdvanceTurnOp(stateById, "combat.order", "combat.active", "combat.round", delta = 1, revealHidden = false)
        val afterId1 = BoardSnapshot(state = stateById).apply(listOf(idStep1!!)) { error("unused") }.snapshot.state
        assertEquals("mage", afterId1["combat"]!!.jsonObject["active"]!!.jsonPrimitive.content)
        assertEquals(2, afterId1["combat"]!!.jsonObject["round"]!!.jsonPrimitive.int)

        val idStep2 = compileAdvanceTurnOp(afterId1, "combat.order", "combat.active", "combat.round", delta = 1, revealHidden = false)
        val afterId2 = BoardSnapshot(state = afterId1).apply(listOf(idStep2!!)) { error("unused") }.snapshot.state
        assertEquals("hero", afterId2["combat"]!!.jsonObject["active"]!!.jsonPrimitive.content)
        assertEquals(3, afterId2["combat"]!!.jsonObject["round"]!!.jsonPrimitive.int)

        // Zero delta & bad path rejected
        assertNull(compileAdvanceTurnOp(stateByIndex, "combat.order", "combat.active", "combat.round", delta = 0, revealHidden = false))
        assertNull(compileAdvanceTurnOp(stateByIndex, "_hidden.order", "combat.active", null, delta = 1, revealHidden = false))
    }

    @Test
    fun `filterLocalForViewer strips corkboard keys for hidden or omitted notes while preserving visible and normal keys`() {
        val local = mapOf(
            "p_clues" to obj(
                """{
                  "tab": "clues",
                  "cb:r:note_visible": {"x": 20, "y": 30},
                  "cb:r:npc:ally": {"x": 40, "y": 50},
                  "cb:r:note_hidden": {"x": 80, "y": 80},
                  "cb:r:npc:spy": {"x": 90, "y": 10}
                }"""
            )
        )
        val viewerState = obj(
            """{
              "_entities": {
                "npc:ally": {"name": "Ally"}
              },
              "clues": [
                {"id": "note_visible", "title": "Footprint"}
              ]
            }"""
        )

        // Non-GM view strips hidden/omitted cb: keys while keeping normal & visible cb: keys
        val playerLocal = filterLocalForViewer(
            local = local,
            viewerState = viewerState,
            revealHidden = false,
            omittedEntityIds = setOf("npc:spy"),
        )
        val panelLocal = playerLocal["p_clues"]!!.jsonObject
        assertEquals("clues", panelLocal["tab"]!!.jsonPrimitive.content)
        assertNotNull("Visible note key must remain", panelLocal["cb:r:note_visible"])
        assertNotNull("Visible entity key must remain", panelLocal["cb:r:npc:ally"])
        assertNull("Hidden/unreferenced note key must be stripped", panelLocal["cb:r:note_hidden"])
        assertNull("Omitted entity key must be stripped", panelLocal["cb:r:npc:spy"])

        // GM view preserves all keys
        val gmLocal = filterLocalForViewer(
            local = local,
            viewerState = viewerState,
            revealHidden = true,
            omittedEntityIds = setOf("npc:spy"),
        )
        assertEquals(5, gmLocal["p_clues"]!!.jsonObject.size)
    }
}
