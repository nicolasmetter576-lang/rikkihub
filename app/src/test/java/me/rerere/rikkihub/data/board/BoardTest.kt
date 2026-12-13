package me.rerere.rikkihub.data.board

import kotlinx.coroutines.Job
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.ui.pages.chat.board.BoardMessage
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class BoardTest {
    private fun ops(json: String) = BoardOp.parseList(Json.parseToJsonElement(json))
    private fun obj(json: String) = Json.parseToJsonElement(json).jsonObject

    private fun BoardSnapshot.run(json: String, store: MutableMap<String, String>): BoardSnapshot {
        val edit = apply(ops(json)) { store.getValue(it) }
        store += edit.newBlobs
        return edit.snapshot
    }

    @Test
    fun `merge patch merges objects, deletes nulls, replaces arrays`() {
        val state = obj("""{"hp":10,"bag":["a"],"pos":{"x":1,"y":2},"gone":true}""")
        val merged = state.mergePatch(obj("""{"hp":8,"bag":["b"],"pos":{"y":3},"gone":null}"""))
        assertEquals(obj("""{"hp":8,"bag":["b"],"pos":{"x":1,"y":3}}"""), merged)
    }

    @Test
    fun `changedFrom lists changed and removed top-level keys`() {
        val old = obj("""{"hp":10,"san":5,"gone":1}""")
        val new = obj("""{"hp":8,"san":5,"time":"23:47"}""")
        assertEquals(
            obj("""{"hp":8,"time":"23:47","gone":null}"""),
            new.changedFrom(old),
        )
    }

    @Test
    fun `panel ops add, replace, move, set and remove`() {
        val store = mutableMapOf<String, String>()
        var board = BoardSnapshot().run(
            """[
              {"op":"panel.add","id":"map","title":"Map","type":"free","content":"<svg>A</svg>","background":true},
              {"op":"panel.add","id":"meters","title":"Meters","type":"component","content":"{\"bars\":[]}","pinned":true,"index":0},
              {"op":"state.merge","value":{"hp":82}}
            ]""",
            store,
        )
        assertEquals(listOf("meters", "map"), board.panels.map { it.id })
        assertTrue(board.panels[0].pinned)
        assertEquals("<svg>A</svg>", store[board.panels[1].contentHash])

        board = board.run(
            """[
              {"op":"panel.replace","id":"map","old":"A","new":"B"},
              {"op":"panel.move","id":"map","index":0},
              {"op":"panel.set","id":"meters","title":"Status"}
            ]""",
            store,
        )
        assertEquals(listOf("map", "meters"), board.panels.map { it.id })
        assertEquals("<svg>B</svg>", store[board.panels[0].contentHash])
        assertEquals("Status", board.panels[1].title)
        assertEquals(JsonPrimitive(82), board.state["hp"])

        board = board.run("""[{"op":"panel.remove","id":"map"}]""", store)
        assertEquals(listOf("meters"), board.panels.map { it.id })
    }

    @Test
    fun `a batch is atomic - one failing op changes nothing`() {
        val store = mutableMapOf<String, String>()
        val board = BoardSnapshot().run(
            """[{"op":"panel.add","id":"a","type":"free","content":"x"}]""",
            store,
        )
        val error = assertThrows(BoardOpException::class.java) {
            board.apply(ops("""[{"op":"state.merge","value":{"hp":1}},{"op":"panel.remove","id":"missing"}]""")) {
                store.getValue(it)
            }
        }
        assertTrue(error.message!!.contains("missing"))
        assertTrue(board.state.isEmpty())
    }

    @Test
    fun `replace must match exactly once`() {
        val store = mutableMapOf<String, String>()
        val board = BoardSnapshot().run(
            """[{"op":"panel.add","id":"a","type":"free","content":"<b>x</b><b>x</b>"}]""",
            store,
        )
        val twice = assertThrows(BoardOpException::class.java) {
            board.apply(ops("""[{"op":"panel.replace","id":"a","old":"<b>x</b>","new":"y"}]""")) { store.getValue(it) }
        }
        assertTrue(twice.message!!.contains("more than once"))
        val absent = assertThrows(BoardOpException::class.java) {
            board.apply(ops("""[{"op":"panel.replace","id":"a","old":"zzz","new":"y"}]""")) { store.getValue(it) }
        }
        assertTrue(absent.message!!.contains("not found"))
    }

    @Test
    fun `only the last background panel keeps the flag`() {
        val store = mutableMapOf<String, String>()
        val board = BoardSnapshot().run(
            """[
              {"op":"panel.add","id":"a","type":"free","content":"1","background":true},
              {"op":"panel.add","id":"b","type":"free","content":"2","background":true}
            ]""",
            store,
        )
        assertFalse(board.panels[0].background)
        assertTrue(board.panels[1].background)
    }

    @Test
    fun `size limits reject oversized panels and state`() {
        val big = "x".repeat(BoardLimits.PANEL_BYTES + 1)
        assertThrows(BoardOpException::class.java) {
            BoardSnapshot().apply(listOf(addFree("a", big))) { error("unused") }
        }
        val hugeState = JsonObject(mapOf("s" to JsonPrimitive("y".repeat(BoardLimits.STATE_BYTES))))
        assertThrows(BoardOpException::class.java) {
            BoardSnapshot().apply(listOf(BoardOp.StateSet(hugeState))) { error("unused") }
        }
        val ninePanels = (0 until 9).map { addFree("p$it", "z".repeat(60 * 1024)) }
        val total = assertThrows(BoardOpException::class.java) {
            BoardSnapshot().apply(ninePanels) { error("unused") }
        }
        assertTrue(total.message!!.contains("board exceeds"))
    }

    @Test
    fun `unchanged panels keep their blobs, only new bodies are returned`() {
        val store = mutableMapOf<String, String>()
        val board = BoardSnapshot().run(
            """[
              {"op":"panel.add","id":"a","type":"free","content":"one"},
              {"op":"panel.add","id":"b","type":"free","content":"two"}
            ]""",
            store,
        )
        val edit = board.apply(ops("""[{"op":"panel.set","id":"b","content":"three"}]""")) { store.getValue(it) }
        assertEquals(setOf(boardContentHash("three")), edit.newBlobs.keys)
        assertSame(board.panels[0], edit.snapshot.panels[0])
    }

    @Test
    fun `parse reports the failing op and reason`() {
        val e = assertThrows(BoardOpException::class.java) {
            ops("""[{"op":"note","text":"ok"},{"op":"panel.add","id":"a","type":"weird","content":"x"}]""")
        }
        assertEquals("op #1: unknown panel type \"weird\" (component or free)", e.message)
        assertThrows(BoardOpException::class.java) { ops("""{"op":"note"}""") }
        assertThrows(BoardOpException::class.java) { ops("""[{"op":"fly"}]""") }
    }

    @Test
    fun `notes are collected and do not change the snapshot`() {
        val edit = BoardSnapshot().apply(ops("""[{"op":"note","text":"map redrawn"}]""")) { error("unused") }
        assertEquals(listOf("map redrawn"), edit.notes)
        assertEquals(BoardSnapshot(), edit.snapshot)
    }

    @Test
    fun `resolver follows the selected branch and falls back to base`() {
        val revisions = listOf(
            BoardRevisionRef("r1", "c", "m2", createdAt = 1),
            BoardRevisionRef("r2", "c", "m4a", createdAt = 2),
            BoardRevisionRef("r3", "c", "m4b", createdAt = 3),
            BoardRevisionRef("r4", "c", "m4a", createdAt = 4),
            BoardRevisionRef("other", "d", "m5", createdAt = 5),
            BoardRevisionRef("manual", null, null, createdAt = 6),
        )
        // Reply m4a selected: its newest revision wins.
        assertEquals("r4", resolveBoardRevision(revisions, "c", listOf("m1", "m2", "m3", "m4a"), "base"))
        // Switched to candidate m4b.
        assertEquals("r3", resolveBoardRevision(revisions, "c", listOf("m1", "m2", "m3", "m4b"), "base"))
        // Regenerated m4c has no revision yet: back to m2's.
        assertEquals("r1", resolveBoardRevision(revisions, "c", listOf("m1", "m2", "m3", "m4c"), "base"))
        // Nothing on the path: the conversation's base. Other conversations never leak in.
        assertEquals("base", resolveBoardRevision(revisions, "c", listOf("m5"), "base"))
        assertNull(resolveBoardRevision(revisions, "c", listOf("m1"), null))
    }

    @Test
    fun `panel set with empty dock clears the dock view`() {
        val store = mutableMapOf<String, String>()
        var board = BoardSnapshot().run(
            """[{"op":"panel.add","id":"a","type":"free","content":"x","dock":"<i>d</i>"}]""",
            store,
        )
        assertEquals("<i>d</i>", store[board.panels[0].dockHash])
        board = board.run("""[{"op":"panel.set","id":"a","dock":""}]""", store)
        assertNull(board.panels[0].dockHash)
        val noDock = assertThrows(BoardOpException::class.java) {
            board.apply(ops("""[{"op":"panel.replace","id":"a","old":"d","new":"e","dock":true}]""")) { store.getValue(it) }
        }
        assertTrue(noDock.message!!.contains("no dock view"))
    }

    @Test
    fun `built-in templates parse and apply, every component panel is valid JSON`() {
        val dir = java.io.File("src/main/assets/board/templates")
        val files = dir.walk().filter { it.extension == "json" }.toList()
        assertTrue("no templates found in ${dir.absolutePath}", files.isNotEmpty())
        for (file in files) {
            val json = Json.parseToJsonElement(file.readText()).jsonObject
            assertTrue("${file.path}: name", json["name"]?.jsonPrimitive?.content?.isNotBlank() == true)
            val ops = json["ops"]?.let(BoardOp::parseList).orEmpty()
            if (ops.isEmpty()) continue
            val store = mutableMapOf<String, String>()
            val edit = BoardSnapshot().apply(ops) { store.getValue(it) }
            assertTrue(file.path, edit.snapshot.panels.isNotEmpty())
            edit.snapshot.panels.filter { it.type == BoardPanelType.COMPONENT }.forEach { panel ->
                Json.parseToJsonElement(edit.newBlobs.getValue(panel.contentHash))
            }
        }
    }

    @Test
    fun `component content may be JSON or JSON in a string, other primitives are rejected`() {
        val asJson = BoardOp.parse(Json.parseToJsonElement(
            """{"op":"panel.add","id":"a","type":"component","content":{"type":"text","text":"x"},"dock":{"type":"chip"}}"""
        ).jsonObject) as BoardOp.PanelAdd
        assertEquals("""{"type":"text","text":"x"}""", asJson.content)
        assertEquals("""{"type":"chip"}""", asJson.dock)
        val asString = BoardOp.parse(Json.parseToJsonElement(
            """{"op":"panel.add","id":"a","type":"component","content":"{\"type\":\"text\"}"}"""
        ).jsonObject) as BoardOp.PanelAdd
        assertEquals("""{"type":"text"}""", asString.content)
        val error = runCatching {
            BoardOp.parse(Json.parseToJsonElement("""{"op":"panel.add","id":"a","type":"free","content":3}""").jsonObject)
        }.exceptionOrNull()
        assertTrue(error is BoardOpException && error.message!!.contains("content"))
    }

    @Test
    fun `theme merge patches keys, deletes nulls, while theme set replaces all`() {
        val store = mutableMapOf<String, String>()
        var board = BoardSnapshot().run(
            """[
              {"op":"theme.set","value":{"accent":"#c084fc","radius":14,"dockStyle":"pill"}},
              {"op":"theme.merge","value":{"dockHeight":84,"radius":null}}
            ]""",
            store,
        )
        assertEquals(JsonPrimitive("#c084fc"), board.theme["accent"])
        assertEquals(JsonPrimitive(84), board.theme["dockHeight"])
        assertEquals(JsonPrimitive("pill"), board.theme["dockStyle"])
        assertNull(board.theme["radius"])

        board = board.run("""[{"op":"theme.set","value":{}}]""", store)
        assertTrue(board.theme.isEmpty())
    }

    @Test
    fun `dockOnly, tray flags and whitespace dock clearing behave safely`() {
        val store = mutableMapOf<String, String>()
        var board = BoardSnapshot().run(
            """[
              {"op":"panel.add","id":"hud","title":"HUD","type":"free","content":"<b>HP</b>","dock":"   ","dockOnly":true},
              {"op":"panel.add","id":"mini","title":"Mini","type":"component","content":{"type":"text","text":"hi"},"dock":{"type":"chip","text":"ok"},"tray":true}
            ]""",
            store,
        )
        assertNull(board.panels[0].dockHash)
        assertTrue(board.panels[0].dockOnly)
        assertFalse(board.panels[0].tray)
        assertEquals("""{"type":"chip","text":"ok"}""", store[board.panels[1].dockHash])
        assertTrue(board.panels[1].tray)

        val described = BoardPrompt.describe(board, store)
        assertTrue(described.contains("dockOnly"))
        assertTrue(described.contains("tray"))

        // Omitted dock preserves existing dock; whitespace-only dock clears it.
        board = board.run("""[{"op":"panel.set","id":"mini","title":"Mini 2"}]""", store)
        assertEquals("""{"type":"chip","text":"ok"}""", store[board.panels[1].dockHash])
        board = board.run("""[{"op":"panel.set","id":"mini","dock":"  \n\t  ","tray":false}]""", store)
        assertNull(board.panels[1].dockHash)
        assertFalse(board.panels[1].tray)
    }

    @Test
    fun `legacy DB55 panel and settings JSON decode cleanly with new defaults`() {
        val legacyPanel = JsonInstant.decodeFromString(
            BoardPanel.serializer(),
            """{"id":"s","title":"Status","type":"COMPONENT","contentHash":"abc","pinned":true}""",
        )
        assertFalse(legacyPanel.dockOnly)
        assertFalse(legacyPanel.tray)
        assertNull(legacyPanel.dockHash)
        assertNull(legacyPanel.presetId)
        assertFalse(legacyPanel.userLocked)

        val legacySettings = JsonInstant.decodeFromString(
            BoardSettings.serializer(),
            """{"dockEnabled":true,"dockMaxLines":2}""",
        )
        assertEquals(2, legacySettings.dockMaxLines)
        assertEquals(220, legacySettings.dockMaxHeightDp)
    }

    @Test
    fun `dock layout resolver clamps 26 to 220dp and 30 percent screen, handles empty and tiny windows`() {
        val defaultSettings = BoardSettings(dockMaxLines = 1, dockMaxHeightDp = 220)
        // Empty content with 0 pending frames collapses to null (no 26dp empty bar).
        assertNull(
            BoardDockLayout.resolveDockHeightDp(
                settings = defaultSettings,
                theme = JsonObject(emptyMap()),
                availableHeightDp = 760f,
                measuredHeightDp = 0,
                requestedHeightDp = null,
                hasContent = false,
                pendingFrames = 0,
                hasCustomDockContent = false,
            ),
        )
        // Pending async iframe keeps dock alive while loading.
        assertEquals(
            36,
            BoardDockLayout.resolveDockHeightDp(
                settings = defaultSettings,
                theme = JsonObject(emptyMap()),
                availableHeightDp = 760f,
                measuredHeightDp = 0,
                requestedHeightDp = null,
                hasContent = false,
                pendingFrames = 1,
                hasCustomDockContent = true,
            ),
        )
        // Tiny split-screen window where 30% < 26dp returns null instead of crashing coerceIn.
        assertNull(
            BoardDockLayout.resolveDockHeightDp(
                settings = defaultSettings,
                theme = obj("""{"dockHeight":120}"""),
                availableHeightDp = 80f,
                measuredHeightDp = 60,
                requestedHeightDp = 90,
                hasContent = true,
                pendingFrames = 0,
                hasCustomDockContent = true,
            ),
        )
        // Legacy dockMaxLines=1/2/3 caps auto-extracted classic panels to 26/48/70dp.
        assertEquals(
            26,
            BoardDockLayout.resolveDockHeightDp(
                settings = BoardSettings(dockMaxLines = 1, dockMaxHeightDp = 220),
                theme = JsonObject(emptyMap()),
                availableHeightDp = 800f,
                measuredHeightDp = 96,
                requestedHeightDp = null,
                hasContent = true,
                pendingFrames = 0,
                hasCustomDockContent = false,
            ),
        )
        assertEquals(
            48,
            BoardDockLayout.resolveDockHeightDp(
                settings = BoardSettings(dockMaxLines = 2, dockMaxHeightDp = 220),
                theme = JsonObject(emptyMap()),
                availableHeightDp = 800f,
                measuredHeightDp = 96,
                requestedHeightDp = null,
                hasContent = true,
                pendingFrames = 0,
                hasCustomDockContent = false,
            ),
        )
        // Model explicit theme.dockHeight overrides legacy line cap, clamped to min(userCap, 220, 30% screen).
        assertEquals(
            180,
            BoardDockLayout.resolveDockHeightDp(
                settings = BoardSettings(dockMaxLines = 1, dockMaxHeightDp = 220),
                theme = obj("""{"dockHeight":240}"""),
                availableHeightDp = 600f, // 30% = 180dp
                measuredHeightDp = 40,
                requestedHeightDp = null,
                hasContent = true,
                pendingFrames = 0,
                hasCustomDockContent = true,
            ),
        )
        assertEquals(
            140,
            BoardDockLayout.resolveDockHeightDp(
                settings = BoardSettings(dockMaxLines = 1, dockMaxHeightDp = 140),
                theme = obj("""{"dockHeight":200}"""),
                availableHeightDp = 900f, // 30% = 270dp, user cap 140dp wins
                measuredHeightDp = 40,
                requestedHeightDp = null,
                hasContent = true,
                pendingFrames = 0,
                hasCustomDockContent = true,
            ),
        )
        // requestHeight applies when theme.dockHeight is not fixed.
        assertEquals(
            96,
            BoardDockLayout.resolveDockHeightDp(
                settings = defaultSettings,
                theme = obj("""{"dockHeight":"auto"}"""),
                availableHeightDp = 800f,
                measuredHeightDp = 40,
                requestedHeightDp = 96,
                hasContent = true,
                pendingFrames = 0,
                hasCustomDockContent = true,
            ),
        )
        // Tray target height supports ratio, percentage, and dp clamped to [28%, 72%].
        assertEquals(480f, BoardDockLayout.resolveTrayHeightDp(JsonObject(emptyMap()), 1000f), 0.01f)
        assertEquals(600f, BoardDockLayout.resolveTrayHeightDp(obj("""{"trayHeight":0.6}"""), 1000f), 0.01f)
        assertEquals(720f, BoardDockLayout.resolveTrayHeightDp(obj("""{"trayHeight":"95%"}"""), 1000f), 0.01f)
        assertEquals(280f, BoardDockLayout.resolveTrayHeightDp(obj("""{"trayHeight":100}"""), 1000f), 0.01f)

        // Wide-screen sheet width stays full-width on narrow phones, caps at 640dp on dock/tray, and interpolates to full.
        assertEquals(360f, BoardDockLayout.resolveSheetWidthPx(360f, 640f, 0f), 0.01f)
        assertEquals(360f, BoardDockLayout.resolveSheetWidthPx(360f, 640f, 1f), 0.01f)
        assertEquals(640f, BoardDockLayout.resolveSheetWidthPx(640f, 640f, 0f), 0.01f)
        assertEquals(640f, BoardDockLayout.resolveSheetWidthPx(1040f, 640f, 0f), 0.01f)
        assertEquals(840f, BoardDockLayout.resolveSheetWidthPx(1040f, 640f, 0.5f), 0.01f)
        assertEquals(1040f, BoardDockLayout.resolveSheetWidthPx(1040f, 640f, 1f), 0.01f)
        assertEquals(640f, BoardDockLayout.resolveSheetWidthPx(1040f, 640f, -0.5f), 0.01f)
        assertEquals(1040f, BoardDockLayout.resolveSheetWidthPx(1040f, 640f, 1.8f), 0.01f)
        assertEquals(0f, BoardDockLayout.resolveSheetWidthPx(0f, 640f, 0.5f), 0.01f)
        assertEquals(0f, BoardDockLayout.resolveSheetWidthPx(Float.NaN, 640f, 0.5f), 0.01f)
    }

    private val fullSheet = listOf(
        BoardDetent.HANDLE to 18f,
        BoardDetent.DOCK to 72f,
        BoardDetent.TRAY to 400f,
        BoardDetent.FULL to 800f,
    )

    private fun settle(start: BoardDetent, height: Float, velocity: Float = 0f, detents: List<Pair<BoardDetent, Float>> = fullSheet) =
        BoardDockLayout.settleDetent(detents, start, height, velocity, flingVelocity = 500f, minCommit = 24f)

    @Test
    fun `sheet detents keep the tray clear of its neighbours and stop at the dock with the keyboard up`() {
        fun detents(handle: Float = 18f, dock: Float? = 72f, tray: Float = 400f, full: Float = 800f, cap: Boolean = false) =
            BoardDockLayout.sheetDetents(handle, dock, tray, full, minGap = 96f, capAtDock = cap)
        assertEquals("all four", fullSheet, detents())
        assertEquals("no status bar content", listOf(BoardDetent.HANDLE to 18f, BoardDetent.TRAY to 400f, BoardDetent.FULL to 800f), detents(dock = null))
        assertEquals(
            "a tall status bar pushes the tray up by the minimum gap",
            listOf(BoardDetent.HANDLE to 18f, BoardDetent.DOCK to 220f, BoardDetent.TRAY to 316f, BoardDetent.FULL to 800f),
            detents(dock = 220f, tray = 230f),
        )
        assertEquals(
            "no room for a tray in a short window",
            listOf(BoardDetent.HANDLE to 18f, BoardDetent.DOCK to 72f, BoardDetent.FULL to 300f),
            detents(full = 300f),
        )
        assertEquals("keyboard up", listOf(BoardDetent.HANDLE to 18f, BoardDetent.DOCK to 72f), detents(cap = true))
        assertEquals("keyboard up without status bar", listOf(BoardDetent.HANDLE to 18f), detents(dock = null, cap = true))
        assertEquals("full never sits below the status bar", BoardDetent.FULL to 73f, detents(full = 50f).last())
        assertEquals(
            "status bar turned off: the sheet rises from nothing",
            listOf(BoardDetent.HANDLE to 0f, BoardDetent.TRAY to 400f, BoardDetent.FULL to 800f),
            detents(handle = 0f, dock = null),
        )
    }

    @Test
    fun `slow release within the first gap commits past the threshold and returns short of it`() {
        assertEquals("dock up 20 of 328", BoardDetent.DOCK, settle(BoardDetent.DOCK, 92f))
        assertEquals("dock up 97 of 328", BoardDetent.DOCK, settle(BoardDetent.DOCK, 169f))
        assertEquals("dock up 99 of 328", BoardDetent.TRAY, settle(BoardDetent.DOCK, 171f))
        assertEquals("dock down 23 of 54 (24 minimum)", BoardDetent.DOCK, settle(BoardDetent.DOCK, 49f))
        assertEquals("dock down 24 of 54", BoardDetent.HANDLE, settle(BoardDetent.DOCK, 48f))
        assertEquals("handle up 24 of 54", BoardDetent.DOCK, settle(BoardDetent.HANDLE, 42f))
        assertEquals("handle up 23 of 54", BoardDetent.HANDLE, settle(BoardDetent.HANDLE, 41f))
        assertEquals("full down 119 of 400", BoardDetent.FULL, settle(BoardDetent.FULL, 681f))
        assertEquals("full down 121 of 400", BoardDetent.TRAY, settle(BoardDetent.FULL, 679f))
        assertEquals("tray down 99 of 328", BoardDetent.DOCK, settle(BoardDetent.TRAY, 301f))
        assertEquals("barely moved", BoardDetent.TRAY, settle(BoardDetent.TRAY, 400.3f))
    }

    @Test
    fun `slow release past the first gap goes to the nearest detent, ties the way the drag went`() {
        assertEquals(BoardDetent.TRAY, settle(BoardDetent.DOCK, 550f))
        assertEquals(BoardDetent.FULL, settle(BoardDetent.DOCK, 650f))
        assertEquals("tie going up", BoardDetent.FULL, settle(BoardDetent.HANDLE, 600f))
        assertEquals("full down by half the gap", BoardDetent.TRAY, settle(BoardDetent.FULL, 600f))
        assertEquals("tie going down to the handle", BoardDetent.HANDLE, settle(BoardDetent.TRAY, 45f))
        assertEquals("full pulled down to the handle", BoardDetent.HANDLE, settle(BoardDetent.FULL, 20f))
    }

    @Test
    fun `a fling moves one detent past the current height`() {
        assertEquals("dock flicked up", BoardDetent.TRAY, settle(BoardDetent.DOCK, 72f, velocity = 600f))
        assertEquals("handle flicked up", BoardDetent.DOCK, settle(BoardDetent.HANDLE, 30f, velocity = 3000f))
        assertEquals("tray flicked up", BoardDetent.FULL, settle(BoardDetent.TRAY, 420f, velocity = 600f))
        assertEquals("full flicked down", BoardDetent.TRAY, settle(BoardDetent.FULL, 780f, velocity = -600f))
        assertEquals("tray flicked down", BoardDetent.DOCK, settle(BoardDetent.TRAY, 390f, velocity = -3000f))
        assertEquals("dock flicked down", BoardDetent.HANDLE, settle(BoardDetent.DOCK, 60f, velocity = -600f))
        assertEquals("dragged past the tray then flicked up", BoardDetent.FULL, settle(BoardDetent.DOCK, 450f, velocity = 600f))
        assertEquals("dragged up then flicked back down", BoardDetent.DOCK, settle(BoardDetent.DOCK, 300f, velocity = -600f))
        assertEquals("nothing above full", BoardDetent.FULL, settle(BoardDetent.FULL, 810f, velocity = 900f))
        assertEquals("nothing below the handle", BoardDetent.HANDLE, settle(BoardDetent.HANDLE, 18f, velocity = -900f))
        assertEquals("just under fling speed is a slow release", BoardDetent.DOCK, settle(BoardDetent.DOCK, 80f, velocity = 499f))
    }

    @Test
    fun `settling copes with a capped sheet and a start that is no longer a detent`() {
        val capped = listOf(BoardDetent.HANDLE to 18f, BoardDetent.DOCK to 72f)
        assertEquals("keyboard up: a fling stops at the dock", BoardDetent.DOCK, settle(BoardDetent.DOCK, 90f, velocity = 900f, detents = capped))
        assertEquals("keyboard up: handle pulled up", BoardDetent.DOCK, settle(BoardDetent.HANDLE, 60f, detents = capped))
        assertEquals("start gone: nearest wins", BoardDetent.DOCK, settle(BoardDetent.TRAY, 80f, detents = capped))
        assertEquals("rubber band above full", BoardDetent.FULL, settle(BoardDetent.FULL, 820f))
    }

    @Test
    fun `board layout rest and tray tab fields read old rows and round trip`() {
        val old = JsonInstant.decodeFromString(BoardLayout.serializer(), """{"order":["a"],"pinned":{"a":true}}""")
        assertFalse(old.dockCollapsed)
        assertNull(old.trayView)
        val layout = BoardLayout(dockCollapsed = true, trayView = "all")
        assertEquals(layout, JsonInstant.decodeFromString(BoardLayout.serializer(), JsonInstant.encodeToString(BoardLayout.serializer(), layout)))
        val future = JsonInstant.decodeFromString(BoardLayout.serializer(), """{"dockCollapsed":true,"someLaterField":1}""")
        assertTrue(future.dockCollapsed)
    }

    @Test
    fun `board message parser handles dock metrics, requestHeight and navigation events`() {
        assertEquals(
            BoardMessage.DockMetrics(heightDp = 54, hasContent = true, pendingFrames = 0),
            BoardMessage.parse("""{"type":"dockMetrics","height":53.6,"hasContent":true,"pendingFrames":0}"""),
        )
        assertEquals(
            BoardMessage.DockMetrics(heightDp = 0, hasContent = false, pendingFrames = 0),
            BoardMessage.parse("""{"type":"dockMetrics","height":0,"hasContent":false,"pendingFrames":0}"""),
        )
        assertEquals(BoardMessage.RequestHeight(110), BoardMessage.parse("""{"type":"requestHeight","height":110}"""))
        assertNull(BoardMessage.parse("""{"type":"requestHeight","height":-5}"""))
        assertEquals(BoardMessage.OpenFocus, BoardMessage.parse("""{"type":"openFocus"}"""))
        assertEquals(BoardMessage.OpenTray, BoardMessage.parse("""{"type":"openTray"}"""))
        assertEquals(BoardMessage.CloseTray, BoardMessage.parse("""{"type":"closeTray"}"""))
        assertEquals(BoardMessage.Ready, BoardMessage.parse("""{"type":"ready"}"""))
        assertEquals(BoardMessage.OpenEntity("npc:aria"), BoardMessage.parse("""{"type":"openEntity","entityId":"npc:aria"}"""))
        assertEquals(BoardMessage.LocateEntity("npc:aria"), BoardMessage.parse("""{"type":"locateEntity","entityId":"npc:aria"}"""))
        assertEquals(
            BoardMessage.OpenLightbox(src = "asset:a.webp", caption = "Cover", meta = "Act 1", entityId = "npc:aria"),
            BoardMessage.parse("""{"type":"openLightbox","src":"asset:a.webp","caption":"Cover","meta":"Act 1","entityId":"npc:aria"}"""),
        )
        assertEquals(
            BoardMessage.RequestMediaGen(slotId = "s1", aspect = "16:9", prompt = "rainy street", entityId = "loc:st"),
            BoardMessage.parse("""{"type":"requestMediaGen","slotId":"s1","aspect":"16:9","prompt":"rainy street","entityId":"loc:st"}"""),
        )
        val commit = BoardMessage.parse("""{"type":"commitOps","ops":[{"op":"state.merge","value":{"hp":9}}]}""") as? BoardMessage.CommitOps
        assertNotNull(commit)
        assertEquals(1, commit!!.ops.size)
    }

    @Test
    fun `board message parser drops blank fill and send so an unbound button keeps the draft`() {
        assertEquals(BoardMessage.Fill("go north"), BoardMessage.parse("""{"type":"fill","text":"go north"}"""))
        assertEquals(BoardMessage.Send("go north"), BoardMessage.parse("""{"type":"send","text":"go north"}"""))
        for (text in listOf("", "  ", "\n")) {
            val json = JsonPrimitive(text).toString()
            assertNull(BoardMessage.parse("""{"type":"fill","text":$json}"""))
            assertNull(BoardMessage.parse("""{"type":"send","text":$json}"""))
        }
    }

    @Test
    fun `legacy BoardSettings JSON with writer FORK or AGENT decodes cleanly without writer field`() {
        val fromFork = JsonInstant.decodeFromString(
            BoardSettings.serializer(),
            """{"writer":"FORK","writerModelId":"m1","dockEnabled":false,"instructions":"keep","agentContextTurns":12}""",
        )
        assertEquals("m1", fromFork.writerModelId)
        assertFalse(fromFork.dockEnabled)
        assertEquals("keep", fromFork.instructions)
        val reencoded = JsonInstant.encodeToString(BoardSettings.serializer(), fromFork)
        assertFalse(reencoded.contains("\"writer\""))
        assertFalse("retired settings are dropped when the board is saved again", reencoded.contains("agentContextTurns"))
    }

    @Test
    fun `BoardLogEntry decodes all outcomes plus legacy writer FORK and NO_BLOCK cleanly`() {
        val applied = JsonInstant.decodeFromString(
            BoardLogEntry.serializer(),
            """{"startedAt":1,"conversationId":"c1","replyId":"r1","outcome":"APPLIED","ops":2,"afterReply":true}""",
        )
        assertEquals(BoardLogEntry.Outcome.APPLIED, applied.outcome)
        assertEquals(2, applied.ops)

        val noChange = JsonInstant.decodeFromString(
            BoardLogEntry.serializer(),
            """{"startedAt":2,"conversationId":"c1","replyId":"r2","outcome":"NO_CHANGE","afterReply":true}""",
        )
        assertEquals(BoardLogEntry.Outcome.NO_CHANGE, noChange.outcome)

        val failed = JsonInstant.decodeFromString(
            BoardLogEntry.serializer(),
            """{"startedAt":3,"conversationId":"c1","replyId":"r3","outcome":"FAILED","error":"boom"}""",
        )
        assertEquals(BoardLogEntry.Outcome.FAILED, failed.outcome)
        assertEquals("boom", failed.error)

        val legacyNoBlock = JsonInstant.decodeFromString(
            BoardLogEntry.serializer(),
            """{"startedAt":4,"conversationId":"c1","replyId":"r4","writer":"FORK","outcome":"NO_BLOCK","output":"prose"}""",
        )
        assertEquals(BoardLogEntry.Outcome.FAILED, legacyNoBlock.outcome)
        assertEquals("prose", legacyNoBlock.output)
        assertFalse(legacyNoBlock.afterReply)
        val reencoded = JsonInstant.encodeToString(BoardLogEntry.serializer(), legacyNoBlock)
        assertFalse(reencoded.contains("\"writer\""))

        val unknownOutcome = JsonInstant.decodeFromString(
            BoardLogEntry.serializer(),
            """{"startedAt":5,"conversationId":"c1","replyId":"r5","outcome":"FUTURE_STATE"}""",
        )
        assertEquals(BoardLogEntry.Outcome.FAILED, unknownOutcome.outcome)
    }

    @Test
    fun `BoardRevisionSource omits FORK while keeping AGENT USER MAIN`() {
        assertEquals(listOf("AGENT", "USER", "MAIN"), BoardRevisionSource.entries.map { it.name })
    }

    private fun addFree(id: String, content: String) = BoardOp.PanelAdd(
        id = id, title = id, type = BoardPanelType.FREE, content = content, dock = null, index = null,
        pinned = false, collapsed = false, background = false, bare = false,
    )
}
