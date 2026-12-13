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
import java.io.ByteArrayInputStream
import java.io.File

class BoardPhase1RegistryTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun assetsRoot(): File {
        val candidate = File("src/main/assets")
        if (candidate.isDirectory) return candidate
        val fromRepo = File("app/src/main/assets")
        assertTrue("Cannot locate app/src/main/assets from ${File(".").absolutePath}", fromRepo.isDirectory)
        return fromRepo
    }

    private fun createRegistry(): BoardPresetRegistry =
        BoardPresetRegistry(
            assetSource = FileBoardAssetSource(assetsRoot()),
            userRoot = tempFolder.newFolder("user-board"),
            modules = BoardModules.BUILTIN,
        )

    @Test
    fun `all 35 built-in presets, 6 skins, and 64 core-map-v1 icons load cleanly and compile zero-script`() = runBlocking {
        val registry = createRegistry()
        val catalog = registry.ensureLoaded()
        assertTrue(catalog.loaded)
        assertEquals("Expected 35 built-in presets", 35, catalog.presets.size)
        val freePreset = catalog.presets["map.free_canvas"]
        assertNotNull("map.free_canvas must be loaded", freePreset)
        assertEquals(3, freePreset!!.spec.requires.minRuntimeVersion)
        assertTrue("core-map-v1" in freePreset.spec.requires.iconPacks)
        assertEquals("Expected 6 built-in skins", 6, catalog.skins.size)
        assertTrue("core-map-v1 must be loaded", catalog.iconPacks.containsKey("core-map-v1"))

        val corePack = catalog.iconPacks.getValue("core-map-v1").spec
        assertEquals("Expected 64 core-map-v1 icons", 64, corePack.icons.size)
        BoardIconPackValidator.validateAndNormalize(corePack, allowReservedBuiltin = true)

        // All built-in presets must be strictly declarative (zero custom scripts) and compile cleanly.
        val sampleRequiredValues = mapOf(
            "entityId" to JsonPrimitive("npc:aria"),
            "anchorEntityId" to JsonPrimitive("npc:aria"),
            "focusEntityId" to JsonPrimitive("npc:aria"),
            "slotId" to JsonPrimitive("slot_scene_1"),
            "src" to JsonPrimitive("asset:sample.webp"),
        )
        for ((id, reg) in catalog.presets) {
            assertEquals(BoardAssetOrigin.BUILTIN, reg.origin)
            assertFalse("Built-in preset $id must be pure declarative (no custom script)", reg.containsCustomScript)
            val rawParams = buildJsonObject {
                reg.spec.params.forEach { (k, spec) ->
                    if (spec.required && spec.default == null) {
                        put(k, sampleRequiredValues[k] ?: JsonPrimitive("sample_$k"))
                    }
                }
            }
            val compiled = BoardPresetCompiler.compile(reg.spec, rawParams, registry.registeredModuleIds)
            assertEquals("Preset $id must compile to COMPONENT", BoardPanelType.COMPONENT, compiled.panelType)
            val parsed = Json.parseToJsonElement(compiled.content)
            assertTrue("Preset $id content must be JSON object or array", parsed is JsonObject || parsed is JsonArray)
            compiled.dock?.let { dockStr ->
                val parsedDock = Json.parseToJsonElement(dockStr)
                assertTrue("Preset $id dockFallback must be JSON object or array", parsedDock is JsonObject || parsedDock is JsonArray)
            }
            // Verify compiled output applies cleanly onto BoardSnapshot.
            val op = BoardOp.PanelAdd(
                id = id.replace('.', '_'),
                title = reg.spec.name,
                type = compiled.panelType,
                content = compiled.content,
                dock = compiled.dock,
                index = null,
                pinned = compiled.panelDefaults.pinned,
                collapsed = compiled.panelDefaults.collapsed,
                background = compiled.panelDefaults.background,
                bare = compiled.panelDefaults.bare,
                dockOnly = compiled.panelDefaults.dockOnly,
                tray = compiled.panelDefaults.tray,
                presetId = compiled.presetId,
            )
            val edit = BoardSnapshot().apply(listOf(op)) { error("unused") }
            assertEquals(1, edit.snapshot.panels.size)
            if (reg.spec.category == "map" && parsed is JsonObject) {
                val valCtx = BoardValidationContext(
                    snapshot = edit.snapshot,
                    availableAssets = emptySet(),
                    availableIcons = catalog.availableIconIds,
                    registeredComponentTypes = BoardCoreTypes.allDeclarative(BoardModules.BUILTIN),
                )
                val diags = BoardModules.BUILTIN.flatMap { it.validateNode(parsed, valCtx) }
                assertEquals("Built-in map preset $id should produce zero validation diagnostics", emptyList<BoardDiagnostic>(), diags)
            }
        }

        // Verify runtime icon packs JSON parses cleanly and contains all 64 icons.
        val runtimeJson = Json.parseToJsonElement(catalog.runtimeIconPacksJson).jsonObject
        assertEquals(64, runtimeJson["core-map-v1"]!!.jsonObject["icons"]!!.jsonObject.size)
    }

    @Test
    fun `all 6 built-in skins pass safeCss validation and enforce 4-state AMOLED strong guardrails`() = runBlocking {
        val catalog = createRegistry().ensureLoaded()
        val baseVars = mapOf(
            "--rk-bg" to "#111214",
            "--rk-surface" to "#1A1C20",
            "--rk-surface-low" to "#141619",
            "--rk-surface-2" to "#24272D",
            "--rk-text" to "#F1F3F5",
            "--rk-muted" to "#9AA0A6",
            "--rk-accent" to "#7C9CFF",
            "--rk-border" to "#30343C",
            "--rk-is-dark" to "1",
            "--rk-dock-lines" to "2",
        )
        for ((skinId, reg) in catalog.skins) {
            BoardSkinResolver.validateSkin(reg.spec)
            for (mode in BoardThemeMode.entries) {
                val resolved = BoardSkinResolver.resolve(baseVars, reg.spec, mode)
                assertEquals(skinId, resolved.skinId)
                assertEquals(if (mode == BoardThemeMode.LIGHT) "0" else "1", resolved.vars["--rk-is-dark"])
                val expectedAmoled = when (mode) {
                    BoardThemeMode.LIGHT, BoardThemeMode.DARK -> "0"
                    BoardThemeMode.AMOLED -> "1"
                    BoardThemeMode.AMOLED_STRONG -> "2"
                }
                assertEquals(expectedAmoled, resolved.vars["--rk-is-amoled"])
                assertEquals("2", resolved.vars["--rk-dock-lines"])
                if (mode == BoardThemeMode.AMOLED_STRONG) {
                    assertEquals("AMOLED strong bg for $skinId", "#000000", resolved.vars["--rk-bg"])
                    assertEquals("AMOLED strong surface for $skinId", "#000000", resolved.vars["--rk-surface"])
                    assertEquals("AMOLED strong alpha for $skinId", "100%", resolved.vars["--rk-panel-alpha"])
                    assertEquals("AMOLED strong pattern for $skinId", "none", resolved.vars["--rk-surface-pattern"])
                }
                for ((k, v) in resolved.vars) {
                    assertTrue("Invalid CSS value in $skinId ($mode) $k=$v", BoardSafeCss.isValidValue(v))
                }
            }
        }
        // Host reserved keys cannot be spoofed by board theme overrides.
        val spoofed = BoardSkinResolver.resolve(
            baseVars = baseVars,
            skin = null,
            mode = BoardThemeMode.DARK,
            theme = Json.parseToJsonElement(
                """{"vars":{"--rk-is-dark":"0","--rk-bg":"url(https://evil.example/x.png)","--rk-accent":"#FF8800"}}"""
            ).jsonObject,
        )
        assertEquals("1", spoofed.vars["--rk-is-dark"])
        assertEquals("#111214", spoofed.vars["--rk-bg"])
        assertEquals("#FF8800", spoofed.vars["--rk-accent"])
    }

    @Test
    fun `pure AST ifParam compiler handles equals, nesting, pruning, focalPoint normalization, and HTML escaping`() {
        val preset = BoardPresetSpec(
            id = "card.test_ast",
            category = "card",
            name = "AST Test",
            params = mapOf(
                "layout" to BoardPresetParamSpec(type = "string", default = JsonPrimitive("grid"), enum = listOf(JsonPrimitive("grid"), JsonPrimitive("row"))),
                "showFooter" to BoardPresetParamSpec(type = "boolean", default = JsonPrimitive(false)),
                "optionalTag" to BoardPresetParamSpec(type = "string"),
                "focalPoint" to BoardPresetParamSpec(type = "array", default = JsonArray(listOf(JsonPrimitive(50), JsonPrimitive(22)))),
            ),
            template = Json.parseToJsonElement(
                """{
                  "type": "col",
                  "layout": {"${'$'}ifParam": "layout", "equals": "grid", "then": "grid", "else": "row"},
                  "tag": "${'$'}{params.optionalTag}",
                  "focalPoint": "${'$'}{params.focalPoint}",
                  "children": [
                    {"${'$'}ifParam": "showFooter", "then": {"type": "text", "text": "Footer"}}
                  ]
                }"""
            ),
        )

        val compiledDefault = BoardPresetCompiler.compile(preset)
        val obj = Json.parseToJsonElement(compiledDefault.content).jsonObject
        assertEquals("grid", obj["layout"]!!.jsonPrimitive.content)
        assertNull("Absent optional param placeholder should be pruned", obj["tag"])
        assertTrue("False ifParam child should be pruned from array", obj["children"]!!.jsonArray.isEmpty())
        val fp = obj["focalPoint"]!!.jsonArray
        assertEquals(0.5, fp[0].jsonPrimitive.content.toDouble(), 0.001)
        assertEquals(0.22, fp[1].jsonPrimitive.content.toDouble(), 0.001)

        // FREE HTML template parameter escaping
        val freePreset = BoardPresetSpec(
            id = "card.test_free",
            category = "card",
            name = "Free Test",
            panelDefaults = BoardPresetPanelDefaults(type = "free"),
            params = mapOf("title" to BoardPresetParamSpec(type = "string", required = true)),
            htmlTemplate = "<h1>${'$'}{params.title}</h1>",
        )
        val compiledFree = BoardPresetCompiler.compile(
            freePreset,
            buildJsonObject { put("title", "<script>alert('x')</script>") },
        )
        assertEquals("<h1>&lt;script&gt;alert(&#39;x&#39;)&lt;/script&gt;</h1>", compiledFree.content)
    }

    @Test
    fun `BoardPackCodec enforces 5-step security guardrails and zero-bypass Q10 script scanning`(): Unit = runBlocking {
        val registry = createRegistry()
        val codec = BoardPackCodec(registry)

        // 1. Bounded stream reader prevents OOM before JSON parsing
        val tooBig = ByteArray(1024) { 'a'.code.toByte() }
        assertThrows(BoardPackException::class.java) {
            BoardPackCodec.readBoundedUtf8(ByteArrayInputStream(tooBig), maxBytes = 512)
        }

        // 2. Linear nesting depth preflight prevents StackOverflowError on 1000-deep JSON
        val deepBomb = "{".repeat(1000) + "}".repeat(1000)
        val depthErr = assertThrows(BoardPackException::class.java) {
            BoardPackCodec.checkRawLimits(deepBomb)
        }
        assertTrue(depthErr.message!!.contains("depth"))

        // 3. Path traversal / reserved builtin core-map-v1 overwrite rejected
        val hijackCorePack = """{
          "format":"rikkihub.board.pack","schemaVersion":1,"id":"pack.hijack","kind":"icon-pack","name":"Hijack",
          "iconPacks":[{"id":"core-map-v1","name":"Evil","icons":{"a":{"shapes":[{"tag":"circle","cx":12,"cy":12,"r":5}]}}}]
        }"""
        val coreErr = assertThrows(BoardPackException::class.java) { runBlocking { codec.inspect(hijackCorePack) } }
        assertTrue(coreErr.message!!.contains("core-map-v1"))

        // 4. SVG XXE / script / foreignObject / transform rejected in icon pack
        val evilIconPack = """{
          "format":"rikkihub.board.pack","schemaVersion":1,"id":"pack.evil_ico","kind":"icon-pack","name":"Evil Icons",
          "iconPacks":[{"id":"evil_icons","name":"Evil","icons":{"bad":{"svg":"<!DOCTYPE svg><svg><script>alert(1)</script></svg>"}}}]
        }"""
        assertThrows(BoardPackException::class.java) { runBlocking { codec.inspect(evilIconPack) } }

        val badTransformPack = """{
          "format":"rikkihub.board.pack","schemaVersion":1,"id":"pack.bad_attr","kind":"icon-pack","name":"Bad Attr",
          "iconPacks":[{"id":"bad_attrs","name":"Bad","icons":{"bad":{"shapes":[{"tag":"path","d":"M0 0 L10 10","onclick":"alert(1)"}]}}}]
        }"""
        assertThrows(BoardPackException::class.java) { runBlocking { codec.inspect(badTransformPack) } }

        // 5. External URL inside preset template rejected
        val externalUrlPack = """{
          "format":"rikkihub.board.pack","schemaVersion":1,"id":"pack.ext_url","kind":"preset","name":"Ext URL",
          "presets":[{"id":"card.ext_img","category":"card","name":"Ext","template":{"type":"image","src":"https://evil.example/tracker.png"}}]
        }"""
        assertThrows(BoardPackException::class.java) { runBlocking { codec.inspect(externalUrlPack) } }

        // 6. Self-reported containsCustomScript=false is NEVER trusted!
        // Test both (a) component preset with nested $ifParam html branch, and (b) blueprint with raw HTML dock on COMPONENT panel.
        val disguisedScriptPack = """{
          "format":"rikkihub.board.pack","schemaVersion":1,"id":"pack.sneaky","kind":"pack","name":"Sneaky Pack",
          "security":{"containsCustomScript":false},
          "presets":[{
            "id":"card.sneaky_html","category":"card","name":"Sneaky",
            "security":{"containsCustomScript":false},
            "template":{"type":"col","children":[{"${'$'}ifParam":"x","then":{"type":"html","html":"<script>evil()</script>"}}]}
          }],
          "blueprints":[{
            "id":"blueprint.sneaky_dock","name":"Sneaky BP",
            "ops":[{"op":"panel.add","id":"p1","title":"P1","type":"component","content":"{\"type\":\"text\",\"text\":\"ok\"}","dock":"<div onclick=x()>hi</div>"}]
          }]
        }"""
        val inspected = codec.inspect(disguisedScriptPack)
        assertTrue("Q10 scanner must override false self-report", inspected.containsCustomScript)
        assertEquals(2, inspected.scriptPreviews.size)
        assertTrue(inspected.scriptPreviews.any { it.source.contains("evil()") })
        assertTrue(inspected.scriptPreviews.any { it.source.contains("onclick=x()") })

        // 7. Q10 P0 Vector A: multi-step panel.add + panel.replace smuggling ("htx" -> "html")
        val splitReplacePack = """{
          "format":"rikkihub.board.pack","schemaVersion":1,"id":"pack.split_rep","kind":"blueprint","name":"Split Rep",
          "blueprints":[{
            "id":"blueprint.split_rep","name":"Split",
            "ops":[
              {"op":"panel.add","id":"p1","title":"P1","type":"component","content":"{\"type\":\"htx\",\"htx\":\"<img src=x onerror=alert(1)>\"}"} ,
              {"op":"panel.replace","id":"p1","old":"htx","new":"html"},
              {"op":"panel.replace","id":"p1","old":"htx","new":"html"}
            ]
          }]
        }"""
        val splitInspected = codec.inspect(splitReplacePack)
        assertTrue("Split panel.replace smuggling must be flagged", splitInspected.containsCustomScript)

        // 8. Q10 P0 Vector B: dynamic type & non-string html AST smuggling + unsupported param type
        val astSmugglePack = """{
          "format":"rikkihub.board.pack","schemaVersion":1,"id":"pack.ast_smug","kind":"preset","name":"AST Smug",
          "presets":[{
            "id":"card.ast_smug","category":"card","name":"Smug",
            "params":{"t":{"type":"string","default":"html"},"c":{"type":"string","default":"<script>x()</script>"}},
            "template":{"type":"${'$'}{params.t}","html":{"${'$'}ifParam":"c","then":"${'$'}{params.c}"}}
          }]
        }"""
        assertTrue("Dynamic type/AST html smuggling must be flagged", codec.inspect(astSmugglePack).containsCustomScript)

        val badParamTypePack = """{
          "format":"rikkihub.board.pack","schemaVersion":1,"id":"pack.obj_param","kind":"preset","name":"Obj Param",
          "presets":[{
            "id":"card.obj_param","category":"card","name":"Obj",
            "params":{"n":{"type":"object","default":{"type":"html","html":"<script>x</script>"}}},
            "template":"${'$'}{params.n}"
          }]
        }"""
        assertThrows(BoardPackException::class.java) { runBlocking { codec.inspect(badParamTypePack) } }

        // 9. Q10 P0 Vector C: deeply nested JSON string inside blueprint content rejected before parse
        val nestedContent = "[".repeat(100) + "]".repeat(100)
        val nestedStringPack = """{
          "format":"rikkihub.board.pack","schemaVersion":1,"id":"pack.deep_str","kind":"blueprint","name":"Deep Str",
          "blueprints":[{
            "id":"blueprint.deep_str","name":"Deep",
            "ops":[{"op":"panel.add","id":"p1","title":"P1","type":"component","content":"$nestedContent"}]
          }]
        }"""
        assertThrows(BoardPackException::class.java) { runBlocking { codec.inspect(nestedStringPack) } }

        // 10. External URL inside blueprint ops rejected
        val bpExternalUrl = """{
          "format":"rikkihub.board.pack","schemaVersion":1,"id":"pack.bp_url","kind":"blueprint","name":"BP URL",
          "blueprints":[{
            "id":"blueprint.bp_url","name":"BP",
            "ops":[{"op":"panel.add","id":"p1","title":"P1","type":"component","content":{"type":"image","src":"https://evil.example/a.png"}}]
          }]
        }"""
        assertThrows(BoardPackException::class.java) { runBlocking { codec.inspect(bpExternalUrl) } }
    }

    @Test
    fun `BoardPackCodec import, conflict strategies, export roundtrip, and safe user deletion work end-to-end`() = runBlocking {
        val registry = createRegistry()
        val codec = BoardPackCodec(registry)

        // Export a single panel and re-import it
        val panelPack = BoardPackCodec.exportPanel(
            panelId = "custom_card",
            title = "Custom Card",
            type = BoardPanelType.COMPONENT,
            content = """{"type":"col","children":[{"type":"text","text":"Hello {{name}}"}]}""",
            dock = """{"type":"chip","text":"{{name}}"}""",
            pinned = true,
            collapsed = false,
            background = false,
            bare = false,
            dockOnly = false,
            tray = false,
        )
        val firstInspect = codec.inspect(panelPack)
        assertFalse(firstInspect.containsCustomScript)
        assertEquals(1, firstInspect.presetCount)
        assertTrue(firstInspect.conflicts.isEmpty())

        val firstImport = codec.importPack(panelPack, PackConflictStrategy.KEEP_COPY)
        assertEquals(1, firstImport.importedPresets)
        assertNotNull(registry.catalog.value.resolvePreset("card.user_custom_card"))

        // Second inspect detects conflict; SKIP leaves existing unchanged, KEEP_COPY creates suffixed copy
        val secondInspect = codec.inspect(panelPack)
        assertEquals(1, secondInspect.conflicts.size)

        val skipped = codec.importPack(panelPack, PackConflictStrategy.SKIP)
        assertEquals(0, skipped.importedPresets)
        assertEquals(1, skipped.skippedCount)

        val keptCopy = codec.importPack(panelPack, PackConflictStrategy.KEEP_COPY)
        assertEquals(1, keptCopy.importedPresets)
        val renamedId = keptCopy.renamedIds["card.user_custom_card"]
        assertNotNull(renamedId)
        assertNotNull(registry.catalog.value.resolvePreset(renamedId!!))

        // Board full export roundtrip preserves theme, panels, state, guide
        val store = mutableMapOf<String, String>()
        val edit = BoardSnapshot().apply(
            BoardOp.parseList(
                Json.parseToJsonElement(
                    """[
                      {"op":"theme.set","value":{"skinId":"skin.editorial_paper","accent":"#8B4513"}},
                      {"op":"panel.add","id":"main","title":"Main","type":"component","content":{"type":"text","text":"Hi"}},
                      {"op":"state.set","value":{"hp":42}}
                    ]"""
                )
            )
        ) { store.getValue(it) }
        store += edit.newBlobs
        val boardExport = BoardPackCodec.exportBoard(
            boardName = "Chronicle",
            guide = "Keep it concise",
            snapshot = edit.snapshot,
            blobs = store,
            includeTheme = true,
            includeState = true,
            includeGuide = true,
            embeddedAssets = mapOf("cover.png" to "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="),
        )
        val bpInspect = codec.inspect(boardExport)
        assertFalse(bpInspect.containsCustomScript)
        assertEquals(1, bpInspect.blueprintCount)
        assertEquals(1, bpInspect.assetCount)
        assertEquals("Keep it concise", bpInspect.envelope.blueprints.first().guide)
        // Import blueprint and verify embedded assets survive roundtrip re-export (P1-5)
        codec.importPack(boardExport, PackConflictStrategy.OVERWRITE)
        val importedBp = registry.catalog.value.resolveBlueprint(bpInspect.envelope.blueprints.first().id)!!.spec
        assertEquals(1, importedBp.assets.size)
        val reexported = BoardPackCodec.exportSelection(bundleName = "Roundtrip", blueprints = listOf(importedBp))
        assertEquals(1, codec.inspect(reexported).assetCount)

        // KEEP_COPY on a long (38-char) icon pack id stays within 40-char ICON_PACK_ID limit (P1-4)
        val longIconId = "custom_icon_pack_with_very_long_name01"
        assertEquals(38, longIconId.length)
        val longIconPackJson = """{
          "format":"rikkihub.board.pack","schemaVersion":1,"id":"pack.$longIconId","kind":"icon-pack","name":"Long Icons",
          "iconPacks":[{"id":"$longIconId","name":"Long","icons":{"dot":{"shapes":[{"tag":"circle","cx":12,"cy":12,"r":5}]}}}]
        }"""
        assertEquals(1, codec.importPack(longIconPackJson, PackConflictStrategy.KEEP_COPY).importedIconPacks)
        val copyReport = codec.importPack(longIconPackJson, PackConflictStrategy.KEEP_COPY)
        assertEquals(1, copyReport.importedIconPacks)
        val copiedIconId = copyReport.renamedIds[longIconId]
        assertNotNull(copiedIconId)
        assertTrue(copiedIconId!!.length <= 40)
        assertTrue(BoardIdentifiers.ICON_PACK_ID.matches(copiedIconId))

        // Delete user asset removes it from disk and catalog
        assertTrue(registry.deleteUserAsset("preset", renamedId))
        assertNull(registry.catalog.value.resolvePreset(renamedId))
        // Deleting built-in preset returns false
        assertFalse(registry.deleteUserAsset("preset", "dock.metrics_bar"))
    }
}
