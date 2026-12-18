package me.rerere.rikkihub.data.board

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.db.dao.BoardDAO
import me.rerere.rikkihub.data.db.entity.BoardRevisionEntity
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

/**
 * 2.97.1–2.97.3: base64 avatars saved as board images, preset texts in the App language (`${t.key}`), import checks in
 * every language, and the main model's note without inline images. Several cases reproduced bugs found in review.
 */
class BoardAssetsAndLocalizationTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun assetsRoot(): File =
        File("src/main/assets").takeIf { it.isDirectory } ?: File("app/src/main/assets")

    private var catalogs = 0
    private fun loadCatalog(): BoardPresetCatalog = runBlocking {
        BoardPresetRegistry(FileBoardAssetSource(assetsRoot()), tempFolder.newFolder("user-board-${catalogs++}"), BoardModules.BUILTIN)
            .ensureLoaded()
    }

    private fun newDraft(catalog: BoardPresetCatalog = loadCatalog()) =
        BoardAgent.Draft(BoardSnapshot(), emptyMap(), catalog, emptyMap(), BoardModules.BUILTIN)

    private fun call(draft: BoardAgent.Draft, name: String, args: String): String = runBlocking {
        draft.tools.first { it.name == name }.execute(Json.parseToJsonElement(args))
            .filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    }

    private val png1 = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAACAAAAAgCAIAAAD8GO2jAAAAKklEQVR4nGO4U2FDU8QwasGoBaMWjFowasGoBaMWjFowasGoBaMWjFowasGoBaMWDBULAMS4QFsMHHJ3AAAAAElFTkSuQmCC",
    )
    private val png2 = png1 + byteArrayOf(0, 1, 2, 3)

    private fun uri(bytes: ByteArray, mime: String = "png") = "data:image/$mime;base64," + Base64.getEncoder().encodeToString(bytes)
    private fun nameOf(bytes: ByteArray, ext: String = "png") =
        "img-" + MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }.take(16) + ".$ext"

    // ---------- Avatars ----------

    @Test
    fun `a base64 avatar is staged under its content name and the state keeps only the name`() {
        val draft = newDraft()
        val out = call(draft, "board_entity_upsert", """{"entities":[{"id":"actor:a","name":"A","avatar":"${uri(png1)}"}]}""")
        val name = nameOf(png1)
        assertTrue(out, out.contains("AVATAR_SAVED") && out.contains("asset:$name"))
        assertEquals(setOf(name), draft.stagedAssets.keys)
        assertTrue(draft.stagedAssets.getValue(name).contentEquals(png1))
        val avatar = draft.currentSnapshot().state["_entities"]!!.jsonObject["actor:a"]!!.jsonObject["avatar"]!!.jsonPrimitive.content
        assertEquals("asset:$name", avatar)
        assertFalse(JsonInstant.encodeToString(JsonObject.serializer(), draft.currentSnapshot().state).contains("base64"))
        assertTrue(name in draft.availableAssets())
    }

    @Test
    fun `a jpeg avatar with MIME line breaks decodes and is saved as jpg`() {
        val draft = newDraft()
        val wrapped = "data:image/jpeg;base64," + Base64.getMimeEncoder().encodeToString(png1 + png1 + png1 + png1)
        val args = JsonObject(mapOf("entities" to Json.parseToJsonElement("""[{"id":"actor:j","avatar":${JsonPrimitive(wrapped)}}]""")))
        call(draft, "board_entity_upsert", args.toString())
        assertTrue(draft.stagedAssets.keys.single().endsWith(".jpg"))
    }

    @Test
    fun `a rejected call leaves no staged image, an earlier accepted one stays`() {
        val draft = newDraft()
        val rejected = call(draft, "board_entity_upsert", """{"entities":[{"id":"actor:a","avatar":"${uri(png1)}"},{"id":"bad id!"}]}""")
        assertTrue(rejected, rejected.startsWith("未应用："))
        assertTrue(draft.stagedAssets.isEmpty())
        assertTrue(draft.accepted.isEmpty())

        call(draft, "board_entity_upsert", """{"entities":[{"id":"actor:a","avatar":"${uri(png1)}"}]}""")
        val second = call(draft, "board_entity_upsert", """{"entities":[{"id":"actor:b","avatar":"${uri(png2)}"},{"id":"actor:c","color":"url(javascript:x)"}]}""")
        assertTrue(second, second.startsWith("未应用："))
        call(draft, "board_entity_upsert", """{"entities":[{"id":"actor:d","avatar":"${uri(png1)}"},{"id":"bad id!"}]}""")
        assertEquals(setOf(nameOf(png1)), draft.stagedAssets.keys)
    }

    @Test
    fun `an avatar replaced or deleted later in the run is not written`() {
        val draft = newDraft()
        call(draft, "board_entity_upsert", """{"entities":[{"id":"actor:a","avatar":"${uri(png1)}"}]}""")
        call(draft, "board_entity_upsert", """{"entities":[{"id":"actor:a","avatar":"${uri(png2)}"}]}""")
        call(draft, "board_entity_upsert", """{"entities":[{"id":"actor:z","avatar":"${uri(png2 + png2)}"}]}""")
        call(draft, "board_entity_upsert", """{"entities":[{"id":"actor:z","delete":true}]}""")
        assertEquals(setOf(nameOf(png2)), draft.stagedAssets.keys)
    }

    @Test
    fun `an avatar still used by another entity, a state key or a panel is written`() {
        val name = nameOf(png1)
        val reused = newDraft()
        call(reused, "board_entity_upsert", """{"entities":[{"id":"actor:a","avatar":"${uri(png1)}"}]}""")
        call(reused, "board_entity_upsert", """{"entities":[{"id":"actor:b","avatar":"asset:$name"}]}""")
        call(reused, "board_entity_upsert", """{"entities":[{"id":"actor:a","delete":true}]}""")
        assertEquals(setOf(name), reused.stagedAssets.keys)

        val stateKey = newDraft()
        call(stateKey, "board_entity_upsert", """{"entities":[{"id":"actor:a","avatar":"${uri(png1)}"}]}""")
        call(stateKey, "board_apply", """{"ops":[{"op":"state.merge","value":{"cover":"asset:$name"}}]}""")
        call(stateKey, "board_entity_upsert", """{"entities":[{"id":"actor:a","delete":true}]}""")
        assertEquals(setOf(name), stateKey.stagedAssets.keys)

        // Review of 2.97.2: an image used only in a panel's content was dropped.
        val panelOnly = newDraft()
        call(panelOnly, "board_entity_upsert", """{"entities":[{"id":"actor:a","avatar":"${uri(png1)}"}]}""")
        call(panelOnly, "board_apply", """{"ops":[{"op":"panel.add","id":"pic","title":"Pic","type":"component","content":[{"type":"image","src":"asset:$name"}]}]}""")
        call(panelOnly, "board_entity_upsert", """{"entities":[{"id":"actor:a","delete":true}]}""")
        assertEquals(setOf(name), panelOnly.stagedAssets.keys)
    }

    @Test
    fun `avatars are capped at the board pack's per-image limit and unsafe ones are refused`() {
        val draft = newDraft()
        val edge = call(draft, "board_entity_upsert", """{"entities":[{"id":"actor:a","avatar":"${uri(ByteArray(BoardPackCodec.MAX_SINGLE_ASSET_BYTES) { 9 })}"}]}""")
        assertTrue(edge, edge.contains("AVATAR_SAVED"))
        val big = call(draft, "board_entity_upsert", """{"entities":[{"id":"actor:b","avatar":"${uri(ByteArray(BoardPackCodec.MAX_SINGLE_ASSET_BYTES + 1) { 7 })}"}]}""")
        assertTrue(big, big.startsWith("未应用：") && big.contains("256 KB"))
        val badBase64 = call(draft, "board_entity_upsert", """{"entities":[{"id":"actor:b","avatar":"data:image/png;base64,A=B=C"}]}""")
        assertTrue(badBase64, badBase64.startsWith("未应用："))
        val svg = call(draft, "board_entity_upsert", """{"entities":[{"id":"actor:b","avatar":"data:image/svg+xml;base64,PHN2Zz48L3N2Zz4="}]}""")
        assertTrue(svg, svg.startsWith("未应用："))
        assertEquals(1, draft.stagedAssets.size)
    }

    // ---------- putAsset / listAssets ----------

    private fun repository(root: File) = BoardRepository(
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(BoardDAO::class.java)) { _, m, _ ->
            throw UnsupportedOperationException("dao.${m.name}")
        } as BoardDAO,
        root,
    )

    @Test
    fun `putAsset leaves only the image, never overwrites, and replaces a part file left by a crash`() = runBlocking {
        val repo = repository(tempFolder.newFolder("assets"))
        val dir = repo.assetDir("b1").apply { mkdirs() }
        File(dir, ".img-bbbb.png.part").writeBytes(png1.copyOf(5))
        File(dir, ".log").mkdirs()
        File(dir, "user.png").writeBytes(png2)
        assertEquals(listOf("user.png"), repo.listAssets("b1").map { it.name })
        assertNull(repo.assetFile("b1", ".img-bbbb.png.part"))

        repo.putAsset("b1", "img-bbbb.png", png1)
        repo.putAsset("b1", "img-bbbb.png", png2)
        assertTrue(File(dir, "img-bbbb.png").readBytes().contentEquals(png1))
        assertFalse(File(dir, ".img-bbbb.png.part").exists())
        assertEquals(listOf("img-bbbb.png", "user.png"), repo.listAssets("b1").map { it.name })
    }

    // ---------- Localized preset texts ----------

    private fun preset(i18n: String, template: String = """{"type":"text","text":"${'$'}{t.k}"}""") =
        JsonInstant.decodeFromString(BoardPresetSpec.serializer(), """{"id":"p.x","category":"card","name":"P","template":$template,"i18n":$i18n}""")

    private fun textOf(spec: BoardPresetSpec, locale: Locale) =
        BoardPresetCompiler.localize(spec, locale).template!!.jsonObject["text"]!!.jsonPrimitive.content

    @Test
    fun `texts come from the App language, then English, then any language, and an undefined key stays as written`() {
        val all = preset("""{"fr":{"strings":{"k":"FR"}},"en":{"strings":{"k":"EN"}},"zh":{"strings":{"k":"ZH"}}}""")
        assertEquals("ZH", textOf(all, Locale.SIMPLIFIED_CHINESE))
        assertEquals("ZH", textOf(all, Locale.forLanguageTag("zh-Hant-TW")))
        assertEquals("FR", textOf(all, Locale.FRANCE))
        assertEquals("EN", textOf(all, Locale.GERMAN))
        assertEquals("EN", textOf(all, Locale.ROOT))
        assertEquals("FR", textOf(preset("""{"fr":{"strings":{"k":"FR"}}}"""), Locale.ENGLISH))
        assertEquals("EN", textOf(preset("""{"en":{"strings":{"k":"EN"}},"zh":{"strings":{}}}"""), Locale.CHINESE))
        assertEquals("", textOf(preset("""{"en":{"strings":{"k":""}},"zh":{"strings":{"k":"ZH"}}}"""), Locale.ENGLISH))
        // Review of 2.97.1: a third-party preset's literal ${t.gold} became empty.
        assertEquals("\${t.k}", textOf(preset("{}"), Locale.ENGLISH))
        assertEquals("cost \${t.gold}", textOf(preset("{}", """{"type":"text","text":"cost ${'$'}{t.gold}"}"""), Locale.ENGLISH))
    }

    @Test
    fun `texts in an HTML template are escaped and params inside a text expand`() {
        val spec = JsonInstant.decodeFromString(BoardPresetSpec.serializer(), """{"id":"p.h","category":"card","name":"H",
            "panelDefaults":{"type":"free"},"htmlTemplate":"<p>${'$'}{t.k} ${'$'}{t.gold}</p>",
            "params":{"n":{"type":"string","default":"<b>"}},
            "i18n":{"en":{"strings":{"k":"<img src=x onerror=alert(1)> ${'$'}{params.n}"}}}}""")
        val content = BoardPresetCompiler.compile(spec, JsonObject(emptyMap()), emptySet(), Locale.ENGLISH).content
        assertFalse(content, content.contains("<img"))
        assertTrue(content, content.contains("&lt;img") && content.contains("&lt;b&gt;") && content.contains("\${t.gold}"))
    }

    @Test
    fun `every built-in preset compiles in English and Chinese with no placeholder left and no Chinese in English`() {
        val catalog = loadCatalog()
        val modules = BoardModules.BUILTIN.map { it.id }.toSet()
        val cjk = Regex("[\\u4e00-\\u9fff]")
        var compiled = 0
        catalog.presets.values.forEach { reg ->
            val params = JsonObject(reg.spec.params.filterValues { it.required }.mapValues { (_, p) ->
                when (p.type.lowercase()) {
                    "entityid" -> JsonPrimitive("actor:hero")
                    "array" -> Json.parseToJsonElement("[]")
                    "boolean" -> JsonPrimitive(true)
                    "integer", "number" -> JsonPrimitive(1)
                    else -> JsonPrimitive("x")
                }
            })
            for (locale in listOf(Locale.ENGLISH, Locale.SIMPLIFIED_CHINESE, Locale.JAPANESE)) {
                val out = try {
                    BoardPresetCompiler.compile(reg.spec, params, modules, locale)
                } catch (e: BoardOpException) {
                    fail("${reg.spec.id} $locale: ${e.message}")
                    return
                }
                val text = out.content + out.dock.orEmpty()
                assertFalse("${reg.spec.id} $locale leftover", text.contains("\${t."))
                if (locale != Locale.SIMPLIFIED_CHINESE) assertFalse("${reg.spec.id} $locale has Chinese", cjk.containsMatchIn(text))
                compiled++
            }
        }
        assertEquals(catalog.presets.size * 3, compiled)
    }

    /** Review of 2.97.1: inspect showed the Chinese categories while the English panel's tabs filtered by the English ones. */
    @Test
    fun `resource grid categories the agent is shown match the panel's tabs in the App language`() {
        val saved = Locale.getDefault()
        try {
            for ((locale, label) in listOf(Locale.ENGLISH to "Common", Locale.SIMPLIFIED_CHINESE to "常用", Locale.GERMAN to "Common")) {
                Locale.setDefault(locale)
                val draft = newDraft()
                val inspected = call(draft, "board_preset_inspect", """{"id":"card.resource_grid"}""").lines().first { it.contains("categories") }
                call(draft, "board_preset_apply", """{"presetId":"card.resource_grid","panelId":"res"}""")
                val panel = draft.currentSnapshot().panels.first { it.id == "res" }
                val categories = Regex("\"categories\":(\\[[^]]*])").find(draft.readBlob(panel.contentHash).orEmpty())?.groupValues?.get(1)
                assertTrue("[$locale] $inspected", inspected.contains(label))
                assertNotNull("[$locale] panel categories", categories)
                assertTrue("[$locale] $categories", categories!!.contains(label))
            }
        } finally {
            Locale.setDefault(saved)
        }
    }

    // ---------- Import checks in every language ----------

    private fun codec() = BoardPackCodec(BoardPresetRegistry(FileBoardAssetSource(assetsRoot()), tempFolder.newFolder("u-${catalogs++}"), BoardModules.BUILTIN))

    private fun pack(presetJson: String) =
        """{"format":"rikkihub.board.pack","schemaVersion":1,"id":"evil","kind":"preset","name":"Evil","presets":[$presetJson]}"""

    @Test
    fun `markup that only one language's texts bring in is flagged as a script`() {
        val catalog = loadCatalog()
        val inTemplate = pack("""{"id":"p.e1","category":"card","name":"E","template":{"type":"${'$'}{t.k}","text":"x","html":""},
            "i18n":{"en":{"strings":{"k":"text"}},"zh":{"strings":{"k":"html"}}}}""")
        assertTrue(codec().inspectAgainst(inTemplate, catalog).containsCustomScript)
        val inDock = pack("""{"id":"p.e2","category":"card","name":"E","template":{"type":"text","text":"x"},
            "dockFallback":"{\"type\":\"${'$'}{t.k}\",\"html\":\"\"}",
            "i18n":{"en":{"strings":{"k":"text"}},"ja":{"strings":{"k":"html"}}}}""")
        assertTrue(codec().inspectAgainst(inDock, catalog).containsCustomScript)
        for (key in listOf("zh-CN", "ZH", "zh_CN", "iw", "he", "")) {
            val spec = preset("""{"en":{"strings":{"k":"text"}},"$key":{"strings":{"k":"html"}}}""", """{"type":"${'$'}{t.k}","text":"x"}""")
            val reachable = listOf(Locale.SIMPLIFIED_CHINESE, Locale.ENGLISH, Locale.forLanguageTag("he"), Locale.ROOT, Locale.GERMAN)
                .any { BoardPresetCompiler.localize(spec, it).template!!.jsonObject["type"]!!.jsonPrimitive.content == "html" }
            assertTrue("key '$key': reachable html must be flagged", !reachable || BoardPresetCompiler.presetContainsScript(spec))
        }
    }

    @Test
    fun `localized image URLs permit web images but reject scripts and files`() {
        val catalog = loadCatalog()
        for (url in listOf("javascript:alert(1)", " https://cdn.example/x.png", "file:///etc/hosts")) {
            val raw = pack("""{"id":"p.e3","category":"card","name":"E","template":{"type":"image","src":"${'$'}{t.u}"},
                "i18n":{"en":{"strings":{"u":"asset:ok.png"}},"fr":{"strings":{"u":"$url"}}}}""")
            if (url.trim().startsWith("https://")) {
                assertFalse(codec().inspectAgainst(raw, catalog).containsCustomScript)
            } else {
                try {
                    codec().inspectAgainst(raw, catalog)
                    fail("not refused: $url")
                } catch (_: BoardPackException) {
                }
            }
        }
    }

}
