package me.rerere.rikkihub.web.routes

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.board.BoardKind
import me.rerere.rikkihub.data.board.BoardOp
import me.rerere.rikkihub.data.board.BoardOpException
import me.rerere.rikkihub.data.board.BoardPanelType
import me.rerere.rikkihub.data.board.BoardPresetRegistry
import me.rerere.rikkihub.data.board.BoardRevisionSource
import me.rerere.rikkihub.data.board.FileBoardAssetSource
import me.rerere.rikkihub.data.board.InMemoryBoardDAO
import me.rerere.rikkihub.data.board.boardContentHash
import me.rerere.rikkihub.data.board.collectLiveReachableAssetNames
import me.rerere.rikkihub.data.board.compilePatchItemOp
import me.rerere.rikkihub.data.board.projectStaleGeneratingSlots
import me.rerere.rikkihub.data.board.validatePlayerStatePatch
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.WEB_JWT_PROVIDER
import me.rerere.rikkihub.web.WEB_OPEN_PROVIDER
import me.rerere.rikkihub.web.WebAuthConfig
import me.rerere.rikkihub.web.WebAuthSecurity
import me.rerere.rikkihub.web.installWebApiBoundary
import me.rerere.rikkihub.web.installWebApiStatusPages
import me.rerere.rikkihub.web.installWebJwtAuth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid

class BoardRoutesTest {

    @get:Rule
    val tmp: TemporaryFolder = TemporaryFolder()

    private fun assetsRoot(): File {
        val candidates = listOf(
            File("src/main/assets"),
            File("app/src/main/assets"),
        )
        return candidates.firstOrNull { File(it, "board/board.html").isFile }
            ?: error("Could not locate app/src/main/assets")
    }

    private fun makeConversation(id: Uuid = Uuid.random(), assistantId: Uuid = Uuid.random()): Conversation {
        val msg = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("hello")),
        )
        return Conversation(
            id = id,
            assistantId = assistantId,
            title = "Test Chat",
            messageNodes = listOf(MessageNode(messages = listOf(msg), selectIndex = 0)),
        )
    }

    @Test
    fun `runtime html includes web-bridge before board js, excludes map editor for read-only views, and enforces strict CSP`() {
        val boardDir = File(assetsRoot(), "board")
        val boardHtml = File(boardDir, "board.html").readText()
        val generated = buildWebBoardRuntimeHtml(boardHtml, includeMapEditor = false)
        val allowed = boardRuntimeAllowedPaths(boardHtml, includeMapEditor = false)

        assertTrue(generated.contains("""<script src="web-bridge.js"></script>"""))
        assertTrue(generated.indexOf("web-bridge.js") < generated.indexOf("board.js"))
        assertFalse(generated.contains("board-map-editor.js"))
        assertFalse(allowed.contains("board-map-editor.js"))
        assertTrue(allowed.contains("web-bridge.js"))
        assertTrue(allowed.contains("board.js"))
        assertTrue(allowed.contains("board.css"))
        assertTrue(allowed.contains("modules/clock.js"))
        assertTrue(generated.contains("script-src 'self'"))
        assertTrue(generated.contains("frame-ancestors 'self'"))
        assertFalse(generated.contains("rikkihub.local"))
    }

    @Test
    fun `BoardRepository getView is strictly read-only and never inserts a board_session row`() = runBlocking {
        val dao = InMemoryBoardDAO()
        val repo = BoardRepository(dao, tmp.newFolder("assets-ro"))
        val convId = Uuid.random().toString()
        val assistantId = Uuid.random().toString()
        val board = repo.createBoard("Persist", BoardKind.PERSISTENT, ownerConversationId = null)
        repo.bindAssistant(assistantId, board.id)

        assertNull(dao.getSession(board.id, convId))
        val view = repo.getView(convId, assistantId, emptyList())
        assertNotNull(view)
        assertEquals(board.id, view!!.board.id)
        assertTrue(view.inherited)
        assertNull("getView must never insert a session row", dao.getSession(board.id, convId))
    }

    @Test
    fun `validatePlayerStatePatch blocks hidden keys, hidden entities, null probes, and mixed arrays while allowing visible and new keys`() = runBlocking {
        val dao = InMemoryBoardDAO()
        val repo = BoardRepository(dao, tmp.newFolder("assets-patch"))
        val convId = Uuid.random().toString()
        val board = repo.createBoard("B", BoardKind.CONVERSATION, convId)
        val stateJson = """
            {
              "hp": 10,
              "secret": "gm-only",
              "clocks": [
                {"id": "c1", "label": "Public", "value": 1},
                {"id": "c_hid", "label": "Ambush", "value": 3, "hidden": true}
              ],
              "_entities": {
                "actor:hero": {"name": "Hero"},
                "actor:spy": {"name": "Spy", "hiddenEntity": true}
              }
            }
        """.trimIndent()
        val rev = repo.commit(
            boardId = board.id,
            base = null,
            conversationId = convId,
            anchorMessageId = null,
            source = BoardRevisionSource.AGENT,
            ops = listOf(BoardOp.StateSet(JsonInstant.parseToJsonElement(stateJson).jsonObject)),
        )
        val view = repo.getView(convId, Uuid.random().toString(), emptyList())!!
        assertEquals(rev.id, view.revision?.id)

        // Allowed: modify visible key + create brand-new non-secret key
        validatePlayerStatePatch(
            view.snapshot,
            view.blobs,
            JsonInstant.parseToJsonElement("""{"hp": 8, "toggleOn": true}""").jsonObject,
        )

        // Blocked: secret key, null probe on hidden key, hidden entity, mixed array overwrite, underscore key
        val forbidden = listOf(
            """{"secret": "x"}""",
            """{"secret": null}""",
            """{"_entities": {"actor:spy": {"name": "Hacked"}}}""",
            """{"clocks": [{"id": "c1", "value": 2}]}""",
            """{"nonexistent": null}""",
            """{"_internal": 1}""",
            """{"nested": {"hidden": "leak"}}""",
        )
        for (raw in forbidden) {
            var threw = false
            try {
                validatePlayerStatePatch(view.snapshot, view.blobs, JsonInstant.parseToJsonElement(raw).jsonObject)
            } catch (_: BoardOpException) {
                threw = true
            }
            assertTrue("Expected BoardOpException for player patch: $raw", threw)
        }
    }

    @Test
    fun `compilePatchItemOp blocks hidden rows and hidden ancestor containers in player mode`() {
        val state = JsonInstant.parseToJsonElement(
            """
            {
              "clocks": [
                {"id": "c1", "label": "Alert", "value": 1},
                {"id": "c_hid", "label": "Secret", "value": 2, "hidden": true}
              ],
              "secretBox": {
                "hidden": true,
                "items": [{"id": "i1", "value": 1}]
              }
            }
            """.trimIndent()
        ).jsonObject

        assertNotNull(compilePatchItemOp(state, "clocks", "c1", "value", JsonPrimitive(2), revealHidden = false))
        assertNull(compilePatchItemOp(state, "clocks", "c_hid", "value", JsonPrimitive(9), revealHidden = false))
        assertNull(compilePatchItemOp(state, "secretBox.items", "i1", "value", JsonPrimitive(9), revealHidden = false))
        // GM view still permitted on hidden row
        assertNotNull(compilePatchItemOp(state, "clocks", "c_hid", "value", JsonPrimitive(9), revealHidden = true))
    }

    @Test
    fun `collectLiveReachableAssetNames blocks hidden-only assets while preserving shared and FREE explicit assets`() = runBlocking {
        val dao = InMemoryBoardDAO()
        val repo = BoardRepository(dao, tmp.newFolder("assets-reach"))
        val convId = Uuid.random().toString()
        val board = repo.createBoard("Assets", BoardKind.CONVERSATION, convId)
        repo.commit(
            boardId = board.id,
            base = null,
            conversationId = convId,
            anchorMessageId = null,
            source = BoardRevisionSource.AGENT,
            ops = listOf(
                BoardOp.StateSet(
                    JsonInstant.parseToJsonElement(
                        """
                        {
                          "_entities": {
                            "actor:hero": {"name": "Hero", "avatar": "asset:shared.png"},
                            "actor:boss": {"name": "Boss", "hiddenEntity": true, "avatar": "asset:boss.png", "portrait": "asset:shared.png"}
                          }
                        }
                        """.trimIndent()
                    ).jsonObject
                ),
                BoardOp.PanelAdd(
                    id = "free1",
                    title = "Free",
                    type = BoardPanelType.FREE,
                    content = """<img src="asset:banner.webp"><script>board.asset("boss.png")</script>""",
                    dock = null,
                    index = 0,
                    pinned = false,
                    collapsed = false,
                    background = false,
                    bare = false,
                ),
            ),
        )
        val view = repo.getView(convId, Uuid.random().toString(), emptyList())!!
        val playerAssets = collectLiveReachableAssetNames(view.snapshot, view.blobs, revealHidden = false)
        assertTrue("shared.png" in playerAssets)
        assertTrue("banner.webp" in playerAssets)
        assertFalse("boss.png must not leak in player mode", "boss.png" in playerAssets)

        val gmAssets = collectLiveReachableAssetNames(view.snapshot, view.blobs, revealHidden = true)
        assertTrue("boss.png" in gmAssets)
        assertTrue("shared.png" in gmAssets)
        assertTrue("banner.webp" in gmAssets)
    }

    @Test
    fun `projectStaleGeneratingSlots resets crashed slots to idle while keeping in-flight slots generating`() {
        val state = JsonInstant.parseToJsonElement(
            """
            {
              "mediaSlots": {
                "dead": {"status": "generating", "requestId": "req-dead"},
                "live": {"status": "generating", "requestId": "req-live"}
              }
            }
            """.trimIndent()
        ).jsonObject
        val projected = projectStaleGeneratingSlots(state, activeRequestIds = setOf("req-live"))
        val slots = projected["mediaSlots"]!!.jsonObject
        assertEquals("idle", slots["dead"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertNull(slots["dead"]!!.jsonObject["requestId"])
        assertEquals("generating", slots["live"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals("req-live", slots["live"]!!.jsonObject["requestId"]!!.jsonPrimitive.content)
    }

    @Test
    fun `ktor board routes enforce auth, anti-spoiler projection, asset sandbox CSP, and action conflict guards`() = testApplication {
        val assets = assetsRoot()
        val boardDir = File(assets, "board")
        val dao = InMemoryBoardDAO()
        val assetStorage = tmp.newFolder("board-assets")
        val repo = BoardRepository(dao, assetStorage)
        val registry = BoardPresetRegistry(FileBoardAssetSource(assets), tmp.newFolder("user-board"))
        val conv = makeConversation()
        val convMap = mutableMapOf(conv.id to conv)
        val board = repo.createBoard("Adventure", BoardKind.CONVERSATION, conv.id.toString())
        repo.putAsset(board.id, "hero.png", byteArrayOf(1, 2, 3, 4))
        repo.putAsset(board.id, "secret.png", byteArrayOf(5, 6, 7, 8))
        repo.putAsset(board.id, "badge.svg", "<svg></svg>".toByteArray())
        repo.putAsset(board.id, "evil.html", "<script>alert(1)</script>".toByteArray())

        repo.commit(
            boardId = board.id,
            base = null,
            conversationId = conv.id.toString(),
            anchorMessageId = conv.currentMessages.last().id.toString(),
            source = BoardRevisionSource.AGENT,
            ops = listOf(
                BoardOp.StateSet(
                    JsonInstant.parseToJsonElement(
                        """
                        {
                          "hp": 12,
                          "secret": "hidden-plot",
                          "clocks": [
                            {"id": "c1", "label": "Alarm", "value": 1, "max": 4},
                            {"id": "c_hid", "label": "Trap", "value": 2, "max": 4, "hidden": true}
                          ],
                          "combat": {
                            "order": [{"id": "u1", "name": "Hero"}, {"id": "u2", "name": "Assassin", "hidden": true}, {"id": "u3", "name": "Mage"}],
                            "active": 0,
                            "round": 1
                          },
                          "_entities": {
                            "actor:hero": {"name": "Hero", "avatar": "asset:hero.png"},
                            "actor:spy": {"name": "Spy", "hiddenEntity": true, "avatar": "asset:secret.png"}
                          }
                        }
                        """.trimIndent()
                    ).jsonObject
                ),
                BoardOp.PanelAdd(
                    id = "status",
                    title = "Status",
                    type = BoardPanelType.COMPONENT,
                    content = """{"type":"image","src":"asset:badge.svg"}""",
                    dock = null,
                    index = 0,
                    pinned = true,
                    collapsed = false,
                    background = false,
                    bare = false,
                ),
            ),
        )

        val authConfig = AtomicReference(WebAuthConfig(jwtEnabled = true, accessPassword = "pw", requireHttps = false))
        val security = WebAuthSecurity(tmp.newFolder("web-auth"))
        val (sessionToken, _) = security.issueSession(authConfig.get())

        application {
            install(ContentNegotiation) { json(JsonInstant) }
            installWebApiStatusPages()
            install(Authentication) { installWebJwtAuth(security) { authConfig.get() } }
            installWebApiBoundary { authConfig.get() }
            routing {
                route("/api") {
                    boardRuntimePublicRoutes { rel ->
                        val f = File(boardDir, rel)
                        if (f.isFile) f.readBytes() else null
                    }
                    authenticate(WEB_OPEN_PROVIDER, WEB_JWT_PROVIDER) {
                        boardRoutes(
                            boardRepository = repo,
                            loadConversation = { id -> convMap[id] },
                            materializeConversation = { _, _ -> },
                            presetRegistry = registry,
                        )
                    }
                }
            }
        }

        // 1. Public runtime HTML & JS work without token and enforce strict CSP + allowlist
        val runtimeHtmlRes = client.get("/api/board/runtime/index.html")
        assertEquals(HttpStatusCode.OK, runtimeHtmlRes.status)
        assertEquals(WEB_BOARD_RUNTIME_CSP, runtimeHtmlRes.headers["Content-Security-Policy"])
        assertEquals("no-store", runtimeHtmlRes.headers[HttpHeaders.CacheControl])
        assertTrue(runtimeHtmlRes.bodyAsText().contains("web-bridge.js"))

        val bridgeRes = client.get("/api/board/runtime/web-bridge.js")
        assertEquals(HttpStatusCode.OK, bridgeRes.status)
        assertTrue(bridgeRes.headers[HttpHeaders.ContentType]!!.startsWith("text/javascript"))

        assertEquals(HttpStatusCode.OK, client.get("/api/board/runtime/board-map-editor.js").status)
        assertTrue(client.get("/api/board/runtime/editor.html").bodyAsText().contains("board-map-editor.js"))
        assertFalse(runtimeHtmlRes.bodyAsText().contains("board-map-editor.js"))
        assertEquals(HttpStatusCode.NotFound, client.get("/api/board/runtime/guide.md").status)

        // 2. Data endpoints require auth
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/board/icons").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/conversations/${conv.id}/board").status)

        // 3. Authenticated GET /board returns player-projected view (zero spoilers)
        val boardRes = client.get("/api/conversations/${conv.id}/board") {
            header(HttpHeaders.Authorization, "Bearer $sessionToken")
        }
        assertEquals(HttpStatusCode.OK, boardRes.status)
        assertEquals("private, no-store", boardRes.headers[HttpHeaders.CacheControl])
        val boardObj = JsonInstant.parseToJsonElement(boardRes.bodyAsText()).jsonObject["board"]!!.jsonObject
        val pathFp = boardObj["pathFingerprint"]!!.jsonPrimitive.content
        val state = boardObj["payload"]!!.jsonObject["state"]!!.jsonObject
        assertFalse(state.containsKey("secret"))
        assertFalse(state["_entities"]!!.jsonObject.containsKey("actor:spy"))
        assertTrue(state["_entities"]!!.jsonObject.containsKey("actor:hero"))
        assertTrue(boardObj["iconRevision"]!!.jsonPrimitive.int >= 1)

        // 4. Assets endpoint enforces anti-spoiler, extension whitelist, private no-store & sandbox CSP
        val heroAsset = client.get("/api/conversations/${conv.id}/board/assets/hero.png?boardId=${board.id}") {
            header(HttpHeaders.Authorization, "Bearer $sessionToken")
        }
        assertEquals(HttpStatusCode.OK, heroAsset.status)
        assertEquals("private, no-store", heroAsset.headers[HttpHeaders.CacheControl])
        assertEquals(WEB_BOARD_ASSET_CSP, heroAsset.headers["Content-Security-Policy"])
        assertEquals(4, heroAsset.bodyAsBytes().size)

        val svgAsset = client.get("/api/conversations/${conv.id}/board/assets/badge.svg?boardId=${board.id}") {
            header(HttpHeaders.Authorization, "Bearer $sessionToken")
        }
        assertEquals(HttpStatusCode.OK, svgAsset.status)
        assertEquals(WEB_BOARD_ASSET_CSP, svgAsset.headers["Content-Security-Policy"])

        assertEquals(
            HttpStatusCode.NotFound,
            client.get("/api/conversations/${conv.id}/board/assets/secret.png?boardId=${board.id}") {
                header(HttpHeaders.Authorization, "Bearer $sessionToken")
            }.status,
        )
        assertEquals(
            HttpStatusCode.NotFound,
            client.get("/api/conversations/${conv.id}/board/assets/evil.html?boardId=${board.id}") {
                header(HttpHeaders.Authorization, "Bearer $sessionToken")
            }.status,
        )

        // 5. Actions: commitOps rejected; player setState on secret rejected; valid setState / patchItem / advanceTurn succeed
        val commitOpsRes = client.post("/api/conversations/${conv.id}/board/actions") {
            header(HttpHeaders.Authorization, "Bearer $sessionToken")
            contentType(ContentType.Application.Json)
            setBody("""{"type":"commitOps","boardId":"${board.id}","pathFingerprint":"$pathFp","revealHidden":false,"ops":[]}""")
        }
        assertEquals(HttpStatusCode.BadRequest, commitOpsRes.status)

        val badSecretPatch = client.post("/api/conversations/${conv.id}/board/actions") {
            header(HttpHeaders.Authorization, "Bearer $sessionToken")
            contentType(ContentType.Application.Json)
            setBody("""{"type":"setState","boardId":"${board.id}","pathFingerprint":"$pathFp","revealHidden":false,"patch":{"secret":"hack"}}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badSecretPatch.status)

        val staleConflict = client.post("/api/conversations/${conv.id}/board/actions") {
            header(HttpHeaders.Authorization, "Bearer $sessionToken")
            contentType(ContentType.Application.Json)
            setBody("""{"type":"setState","boardId":"${board.id}","pathFingerprint":"wrong-fp","revealHidden":false,"patch":{"hp":9}}""")
        }
        assertEquals(HttpStatusCode.Conflict, staleConflict.status)

        val okSetState = client.post("/api/conversations/${conv.id}/board/actions") {
            header(HttpHeaders.Authorization, "Bearer $sessionToken")
            contentType(ContentType.Application.Json)
            setBody("""{"type":"setState","boardId":"${board.id}","pathFingerprint":"$pathFp","revealHidden":false,"patch":{"hp":9}}""")
        }
        assertEquals(HttpStatusCode.OK, okSetState.status)

        val okAdvance = client.post("/api/conversations/${conv.id}/board/actions") {
            header(HttpHeaders.Authorization, "Bearer $sessionToken")
            contentType(ContentType.Application.Json)
            setBody("""{"type":"advanceTurn","boardId":"${board.id}","pathFingerprint":"$pathFp","revealHidden":false,"entriesPath":"combat.order","activePath":"combat.active","roundPath":"combat.round","delta":1}""")
        }
        assertEquals(HttpStatusCode.OK, okAdvance.status)

        // Verify player advanceTurn skipped hidden index 1 -> landed on index 2
        val afterView = repo.getView(conv.id.toString(), conv.assistantId.toString(), conv.currentMessages.map { it.id.toString() })!!
        assertEquals(9, afterView.snapshot.state["hp"]!!.jsonPrimitive.int)
        assertEquals(2, afterView.snapshot.state["combat"]!!.jsonObject["active"]!!.jsonPrimitive.int)

        // 6. PATCH /layout & PATCH /settings (enable GM -> secret asset now accessible)
        val layoutRes = client.patch("/api/conversations/${conv.id}/board/layout") {
            header(HttpHeaders.Authorization, "Bearer $sessionToken")
            contentType(ContentType.Application.Json)
            setBody("""{"boardId":"${board.id}","dockCollapsed":true,"local":[{"panelId":"status","key":"tab","value":2}]}""")
        }
        assertEquals(HttpStatusCode.OK, layoutRes.status)

        val gmRes = client.patch("/api/conversations/${conv.id}/board/settings") {
            header(HttpHeaders.Authorization, "Bearer $sessionToken")
            contentType(ContentType.Application.Json)
            setBody("""{"boardId":"${board.id}","revealHidden":true}""")
        }
        assertEquals(HttpStatusCode.OK, gmRes.status)

        val gmSecretAsset = client.get("/api/conversations/${conv.id}/board/assets/secret.png?boardId=${board.id}") {
            header(HttpHeaders.Authorization, "Bearer $sessionToken")
        }
        assertEquals(HttpStatusCode.OK, gmSecretAsset.status)

        val gmBoardRes = client.get("/api/conversations/${conv.id}/board") {
            header(HttpHeaders.Authorization, "Bearer $sessionToken")
        }
        val gmBoardObj = JsonInstant.parseToJsonElement(gmBoardRes.bodyAsText()).jsonObject["board"]!!.jsonObject
        assertTrue(gmBoardObj["settings"]!!.jsonObject["revealHidden"]!!.jsonPrimitive.boolean)
        assertTrue(gmBoardObj["layout"]!!.jsonObject["dockCollapsed"]!!.jsonPrimitive.boolean)
        assertTrue(gmBoardObj["payload"]!!.jsonObject["state"]!!.jsonObject.containsKey("secret"))
    }
}
