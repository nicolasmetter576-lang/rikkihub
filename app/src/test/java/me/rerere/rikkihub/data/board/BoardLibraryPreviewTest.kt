package me.rerere.rikkihub.data.board

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

class BoardLibraryPreviewTest {

    @Test
    fun `buildPersistentBoardPreviewRequest returns null for empty board and enforces player view otherwise`() {
        val emptySnap = BoardSnapshot()
        assertNull(
            buildPersistentBoardPreviewRequest(
                boardId = "b1",
                headRevisionId = null,
                snapshot = emptySnap,
                blobs = emptyMap(),
            )
        )
        assertNull(
            buildPersistentBoardPreviewRequest(
                boardId = "b1",
                headRevisionId = "rev-1",
                snapshot = emptySnap,
                blobs = emptyMap(),
            )
        )

        val content = """{"type":"text","text":"Visible"}"""
        val hash = boardContentHash(content)
        val snap = BoardSnapshot(
            panels = listOf(BoardPanel(id = "p1", title = "Status", type = BoardPanelType.COMPONENT, contentHash = hash)),
            state = buildJsonObject {
                put("publicHp", 100)
                put("_secretPlot", "hidden spoiler")
            },
        )
        val baseVars = mapOf("--rk-bg" to "#000000", "--rk-is-dark" to "1")
        val req = buildPersistentBoardPreviewRequest(
            boardId = "b1",
            headRevisionId = "rev-2",
            snapshot = snap,
            blobs = mapOf(hash to content),
            mode = "tray",
            widthPx = 720,
            maxHeightPx = 1800,
            themeMode = BoardThemeMode.AMOLED,
            baseVars = baseVars,
        )
        assertNotNull(req)
        req!!
        assertEquals("b1", req.boardId)
        assertFalse("Persistent board library preview must always filter for player view", req.revealHidden)
        assertEquals("tray", req.mode)
        assertEquals(BoardThemeMode.AMOLED, req.themeMode)
        assertEquals(baseVars, req.baseVars)
        assertEquals(720, req.widthPx)
        assertEquals(1800, req.maxHeightPx)
    }

    @Test
    fun `persistentBoardPreviewCacheKey changes when head, timestamp, theme, mode, or dimensions change`() {
        val base = persistentBoardPreviewCacheKey("b1", "rev-1", 100L, BoardThemeMode.LIGHT, "focus", 420, 420, "#FAF9F7")
        assertNotEquals(base, persistentBoardPreviewCacheKey("b1", "rev-2", 100L, BoardThemeMode.LIGHT, "focus", 420, 420, "#FAF9F7"))
        assertNotEquals(base, persistentBoardPreviewCacheKey("b1", "rev-1", 200L, BoardThemeMode.LIGHT, "focus", 420, 420, "#FAF9F7"))
        assertNotEquals(base, persistentBoardPreviewCacheKey("b1", "rev-1", 100L, BoardThemeMode.AMOLED, "focus", 420, 420, "#000000"))
        assertNotEquals(base, persistentBoardPreviewCacheKey("b1", "rev-1", 100L, BoardThemeMode.LIGHT, "dock", 420, 420, "#FAF9F7"))
        assertNotEquals(base, persistentBoardPreviewCacheKey("b1", "rev-1", 100L, BoardThemeMode.LIGHT, "focus", 720, 1800, "#FAF9F7"))
    }

    @Test
    fun `player view filter strips hidden entities and unreferenced spoiler assets from persistent board`() {
        val content = """{"type":"image","src":"asset:public_banner.png"}"""
        val hash = boardContentHash(content)
        val snap = BoardSnapshot(
            panels = listOf(BoardPanel(id = "hero", title = "Hero", type = BoardPanelType.COMPONENT, contentHash = hash)),
            state = buildJsonObject {
                put("_entities", buildJsonObject {
                    put("e_pub", buildJsonObject {
                        put("name", "Alice")
                        put("avatar", "asset:alice.png")
                        put("secret", "hidden note")
                    })
                    put("e_hidden", buildJsonObject {
                        put("name", "Mole")
                        put("hidden", true)
                        put("avatar", "asset:mole_spoiler.png")
                    })
                })
            },
        )
        val blobs = mapOf(hash to content)
        val filtered = BoardStateFilter.filterForViewer(snap.state, revealHidden = false, emitRedactedFlags = true)
        val entities = filtered.state["_entities"] as JsonObject
        assertTrue("Public entity stays visible", entities.containsKey("e_pub"))
        assertFalse("Hidden entity is omitted in player view", entities.containsKey("e_hidden"))
        assertFalse("Entity secret field is stripped", (entities["e_pub"] as JsonObject).containsKey("secret"))

        val allowedAssets = BoardReachableAssets.collectReferencedAssetNames(snap, blobs, revealHidden = false)
        assertTrue(allowedAssets.contains("public_banner.png"))
        assertTrue(allowedAssets.contains("alice.png"))
        assertFalse("Hidden entity avatar must not leak into preview allowlist", allowedAssets.contains("mole_spoiler.png"))
    }

    @Test
    fun `icon pack helpers parse viewBox, order categories, resolve theme tokens, and mark icon wall bare`() {
        val vb = BoardPreviewSamples.parseIconViewBox("0 0 32 32")
        assertEquals(BoardPreviewSamples.IconViewBox(0f, 0f, 32f, 32f), vb)
        assertEquals(BoardPreviewSamples.IconViewBox(0f, 0f, 24f, 24f), BoardPreviewSamples.parseIconViewBox("bad"))

        val vars = mapOf("--rk-accent" to "#3B5CCC", "--rk-ok" to "#15803D")
        assertEquals("#3B5CCC", BoardPreviewSamples.resolveIconColorToken("var(--rk-accent)", vars))
        assertEquals("#15803D", BoardPreviewSamples.resolveIconColorToken("var(--rk-ok, #000)", vars))
        assertEquals("#FF00AA", BoardPreviewSamples.resolveIconColorToken("#FF00AA", vars))
        assertNull(BoardPreviewSamples.resolveIconColorToken("var(--rk-missing)", vars))
        assertNull(BoardPreviewSamples.resolveIconColorToken("   ", vars))

        val pack = BoardIconPackSpec(
            id = "custom-pack",
            name = "Custom Pack",
            icons = linkedMapOf(
                "z_custom" to BoardIconSpec(category = "weather", labelEn = "Rain"),
                "s1" to BoardIconSpec(category = "signal", labelEn = "Alert"),
                "u1" to BoardIconSpec(category = "unit", labelEn = "Hero"),
                "p1" to BoardIconSpec(category = "place", labelEn = "Inn"),
            ),
        )
        assertEquals(listOf("unit", "place", "signal", "weather"), BoardPreviewSamples.iconPackCategories(pack))

        val sample = BoardPreviewSamples.forIconPack(pack, Locale.ENGLISH)
        assertNull(sample.error)
        assertEquals(1, sample.snapshot.panels.size)
        assertTrue("Icon wall preview panel should be bare", sample.snapshot.panels.single().bare)
    }

    @Test
    fun `builtin core-map-v1 icon pack exposes all 4 standard categories with 64 icons`() {
        val raw = File("src/main/assets/board/icons/core-map-v1.json").readText()
        val envelope = JsonInstant.decodeFromString(BoardPackEnvelope.serializer(), raw)
        val pack = envelope.iconPacks.single()
        assertEquals("core-map-v1", pack.id)
        assertEquals(64, pack.icons.size)
        assertEquals(listOf("unit", "place", "object", "signal"), BoardPreviewSamples.iconPackCategories(pack))
    }
}
