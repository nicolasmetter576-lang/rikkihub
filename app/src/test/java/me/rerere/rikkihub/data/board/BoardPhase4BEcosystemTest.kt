package me.rerere.rikkihub.data.board

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaGenerationOutput
import me.rerere.mediagen.model.MediaGenerationStatus
import me.rerere.mediagen.model.MediaGenerationTask
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.rikkihub.data.creator.definition.AssistantRegistry
import me.rerere.rikkihub.data.creator.session.CreatorListObjectsInput
import me.rerere.rikkihub.data.creator.session.CreatorObjectKind
import me.rerere.rikkihub.data.creator.storage.CreatorReadDomain
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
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
import me.rerere.rikkihub.data.management.FakeManagementRoom
import me.rerere.rikkihub.data.management.adapters.board.BoardAssetAdapter
import me.rerere.rikkihub.data.management.adapters.board.BoardAssetCommand
import me.rerere.rikkihub.data.management.common.RiskLevel
import me.rerere.rikkihub.data.management.ports.BoardAssetKind
import me.rerere.rikkihub.data.management.ports.BoardAssetManagementPort
import me.rerere.rikkihub.data.management.proposal.ProposalErrorCode
import me.rerere.rikkihub.data.management.proposal.ProposalServiceError
import me.rerere.rikkihub.data.management.proposal.ProposalStatus
import me.rerere.rikkihub.data.management.proposal.Provenance
import me.rerere.rikkihub.data.management.recovery.AesGcmPayloadCipher
import me.rerere.rikkihub.data.management.runtime.AppSkillsBackend
import me.rerere.rikkihub.data.management.runtime.ManagementRuntime
import me.rerere.rikkihub.data.mutation.MutationDomain
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.BundlePublishResult
import me.rerere.rikkihub.data.repository.CommitOnHeadResult
import me.rerere.rikkihub.data.repository.toSnapshot
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.search.SsrfBlockedException
import me.rerere.tavern.card.CardSpec
import me.rerere.tavern.card.CharacterCard
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

class BoardPhase4BEcosystemTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    // =========================================================================
    // Shared test helpers & in-memory BoardDAO / ManagementRuntime fixtures
    // =========================================================================

    private fun assetsRoot(): File {
        val candidate = File("src/main/assets")
        if (candidate.isDirectory) return candidate
        val fromRepo = File("app/src/main/assets")
        assertTrue("Cannot locate app/src/main/assets from ${File(".").absolutePath}", fromRepo.isDirectory)
        return fromRepo
    }

    private fun createRegistry(userSubdir: String = "user-board-${Uuid.random()}"): BoardPresetRegistry =
        BoardPresetRegistry(
            assetSource = FileBoardAssetSource(assetsRoot()),
            userRoot = tempFolder.newFolder(userSubdir),
            modules = BoardModules.BUILTIN,
        )

    private fun samplePngBytes(): ByteArray =
        Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a8b8AAAAASUVORK5CYII="
        )

    private fun samplePngDataUri(): String =
        "data:image/png;base64," + Base64.getEncoder().encodeToString(samplePngBytes())

    private fun emptyCharacterCard(name: String = "Alice"): CharacterCard =
        CharacterCard(
            spec = CardSpec.V3,
            specVersion = CardSpec.V3_VERSION,
            data = buildJsonObject { put("name", name) },
        )

    private class FakeBoardDAO : BoardDAO {
        val boards = linkedMapOf<String, BoardEntity>()
        val revisions = linkedMapOf<String, BoardRevisionEntity>()
        val blobs = linkedMapOf<Pair<String, String>, BoardBlobEntity>()
        val assistantBindings = linkedMapOf<String, BoardAssistantBindingEntity>()
        val conversationBindings = linkedMapOf<String, BoardConversationBindingEntity>()
        val sessions = linkedMapOf<Pair<String, String>, BoardSessionEntity>()
        var failPublish: Boolean = false

        private val revisionTick = MutableStateFlow(0)
        private fun bump() { revisionTick.value++ }

        override suspend fun getBoard(id: String): BoardEntity? = boards[id]
        override fun observeBoard(id: String): Flow<BoardEntity?> = revisionTick.map { boards[id] }
        override fun observePersistentBoards(): Flow<List<BoardEntity>> =
            revisionTick.map { boards.values.filter { it.kind == BoardKind.PERSISTENT.name }.sortedByDescending { it.updatedAt } }
        override suspend fun getConversationBoards(conversationId: String): List<BoardEntity> =
            boards.values.filter { it.ownerConversationId == conversationId }
        override suspend fun insertBoard(board: BoardEntity) {
            check(board.id !in boards) { "board ${board.id} already exists" }
            boards[board.id] = board
            bump()
        }
        override suspend fun upsertBoard(board: BoardEntity) {
            boards[board.id] = board
            bump()
        }
        override suspend fun setHead(boardId: String, revisionId: String, now: Long) {
            val cur = boards[boardId] ?: return
            boards[boardId] = cur.copy(headRevisionId = revisionId, updatedAt = now)
            bump()
        }
        override suspend fun deleteBoard(id: String) {
            boards.remove(id)
            revisions.entries.removeAll { it.value.boardId == id }
            blobs.entries.removeAll { it.key.first == id }
            assistantBindings.entries.removeAll { it.value.boardId == id }
            conversationBindings.entries.removeAll { it.value.boardId == id }
            sessions.entries.removeAll { it.key.first == id }
            bump()
        }
        override suspend fun getBoardIds(): List<String> = boards.keys.toList()
        override suspend fun getAssistantBinding(assistantId: String): BoardAssistantBindingEntity? = assistantBindings[assistantId]
        override fun observeAssistantBinding(assistantId: String): Flow<BoardAssistantBindingEntity?> =
            revisionTick.map { assistantBindings[assistantId] }
        override fun observeAssistantBindingsOf(boardId: String): Flow<List<BoardAssistantBindingEntity>> =
            revisionTick.map { assistantBindings.values.filter { it.boardId == boardId } }
        override suspend fun upsertAssistantBinding(binding: BoardAssistantBindingEntity) {
            assistantBindings[binding.assistantId] = binding
            bump()
        }
        override suspend fun deleteAssistantBinding(assistantId: String) {
            assistantBindings.remove(assistantId)
            bump()
        }
        override suspend fun getConversationBinding(conversationId: String): BoardConversationBindingEntity? =
            conversationBindings[conversationId]
        override fun observeConversationBinding(conversationId: String): Flow<BoardConversationBindingEntity?> =
            revisionTick.map { conversationBindings[conversationId] }
        override fun observeConversationBindingCount(boardId: String): Flow<Int> =
            revisionTick.map { conversationBindings.values.count { it.boardId == boardId } }
        override suspend fun boardBindings(boardId: String) =
            assistantBindings.values.filter { it.boardId == boardId }.map { BoardBindingRow(it.assistantId, null) } +
                conversationBindings.values.filter { it.boardId == boardId }.map { BoardBindingRow(it.conversationId, it.conversationId) }
        override suspend fun referencesAsset(boardId: String, name: String) =
            getAllRevisions(boardId).any { name in it.state || name in it.theme } || getAllBlobs(boardId).any { name in it.content }
        override suspend fun upsertConversationBinding(binding: BoardConversationBindingEntity) {
            conversationBindings[binding.conversationId] = binding
            bump()
        }
        override suspend fun deleteConversationBinding(conversationId: String) {
            conversationBindings.remove(conversationId)
            bump()
        }
        override suspend fun getSession(boardId: String, conversationId: String): BoardSessionEntity? =
            sessions[boardId to conversationId]
        override fun observeSession(boardId: String, conversationId: String): Flow<BoardSessionEntity?> =
            revisionTick.map { sessions[boardId to conversationId] }
        override suspend fun insertSessionIfAbsent(session: BoardSessionEntity) {
            sessions.putIfAbsent(session.boardId to session.conversationId, session)
            bump()
        }
        override suspend fun setSeenHead(boardId: String, conversationId: String, revisionId: String?) {
            val cur = sessions[boardId to conversationId] ?: return
            sessions[boardId to conversationId] = cur.copy(seenHeadRevisionId = revisionId)
            bump()
        }
        override suspend fun setBase(boardId: String, conversationId: String, revisionId: String) {
            val cur = sessions[boardId to conversationId] ?: return
            sessions[boardId to conversationId] = cur.copy(baseRevisionId = revisionId)
            bump()
        }
        override suspend fun getRevision(id: String): BoardRevisionEntity? = revisions[id]
        override fun observeRevisionRefs(boardId: String, conversationId: String): Flow<List<BoardRevisionRefRow>> =
            revisionTick.map { getRevisionRefsSync(boardId, conversationId) }
        override suspend fun getRevisionRefs(boardId: String, conversationId: String): List<BoardRevisionRefRow> =
            getRevisionRefsSync(boardId, conversationId)
        private fun getRevisionRefsSync(boardId: String, conversationId: String): List<BoardRevisionRefRow> =
            revisions.values
                .filter { it.boardId == boardId && it.conversationId == conversationId }
                .map { BoardRevisionRefRow(it.id, it.conversationId, it.anchorMessageId, it.createdAt) }
        override fun observeHistory(boardId: String, limit: Int): Flow<List<BoardHistoryRow>> =
            revisionTick.map {
                revisions.values.filter { it.boardId == boardId }.sortedByDescending { it.createdAt }.take(limit)
                    .map { BoardHistoryRow(it.id, it.conversationId, it.createdAt, it.source, it.note) }
            }
        override suspend fun getAllRevisions(boardId: String): List<BoardRevisionEntity> =
            revisions.values.filter { it.boardId == boardId }.sortedBy { it.createdAt }
        override suspend fun insertRevision(revision: BoardRevisionEntity) {
            revisions[revision.id] = revision
            bump()
        }
        override suspend fun insertBlobs(blobs: List<BoardBlobEntity>) {
            for (b in blobs) {
                this.blobs.putIfAbsent(b.boardId to b.hash, b)
            }
        }
        override suspend fun getBlobs(boardId: String, hashes: List<String>): List<BoardBlobEntity> =
            hashes.mapNotNull { blobs[boardId to it] }
        override suspend fun getAllBlobs(boardId: String): List<BoardBlobEntity> =
            blobs.values.filter { it.boardId == boardId }
        override suspend fun publishConversationBoard(
            board: BoardEntity,
            revision: BoardRevisionEntity?,
            blobs: List<BoardBlobEntity>,
            binding: BoardConversationBindingEntity,
            session: BoardSessionEntity,
            now: Long,
        ) {
            if (failPublish) throw IllegalStateException("simulated publish failure")
            super.publishConversationBoard(board, revision, blobs, binding, session, now)
        }
    }

    private fun newRepo(): Pair<FakeBoardDAO, BoardRepository> {
        val dao = FakeBoardDAO()
        val assetRoot = tempFolder.newFolder("board-assets-${Uuid.random()}")
        return dao to BoardRepository(dao, assetRoot)
    }

    private fun buildFoggedMapContent(terrainLocked: Boolean = false): String = buildJsonObject {
        put("type", "map")
        put("version", 2)
        put("activeLayer", "L1")
        if (terrainLocked) put("terrainLocked", true)
        putJsonArray("layers") {
            add(buildJsonObject {
                put("id", "L1")
                put("name", "Dungeon")
                putJsonObject("grid") { put("type", "square") }
                put("cols", 4)
                put("rows", 4)
                putJsonObject("fog") {
                    put("enabled", true)
                    put("defaultHidden", true)
                    putJsonArray("revealedCells") {
                        add(JsonArray(listOf(JsonPrimitive(0), JsonPrimitive(0))))
                    }
                }
                putJsonObject("cells") {
                    putJsonObject("0,0") {
                        put("terrain", "floor")
                        put("image", "asset:vis-marker.png")
                    }
                    putJsonObject("3,3") {
                        put("terrain", "trap")
                        put("image", "asset:fog-marker.png")
                    }
                }
            })
        }
    }.toString()

    // =========================================================================
    // E1: BoardAgent.Draft + BoardSnapshotRenderer + BoardReachableAssets
    // =========================================================================

    @Test
    fun `E1 preview tool registration, 2-call quota, player projection, mode and panelIds, staged assets`() = runBlocking {
        // 1. Without previewRenderer -> tool NOT registered
        val draftNoVision = BoardAgent.Draft(
            base = BoardSnapshot(),
            blobs = emptyMap(),
            previewRenderer = null,
        )
        assertFalse(
            "board_preview_snapshot must not be registered when previewRenderer == null",
            draftNoVision.tools.any { it.name == BoardAgent.PREVIEW_SNAPSHOT },
        )

        // 2. With previewRenderer -> tool registered, max 2 calls, always revealHidden=false
        val capturedRequests = mutableListOf<BoardSnapshotCaptureRequest>()
        val fakeRenderer = object : BoardSnapshotRenderer {
            override suspend fun renderDraftThumbnail(request: BoardSnapshotCaptureRequest): BoardSnapshotCaptureResult {
                capturedRequests += request
                return BoardSnapshotCaptureResult(
                    jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()),
                    widthPx = 360,
                    heightPx = 512,
                    truncated = capturedRequests.size == 2,
                )
            }

            override suspend fun renderLongPng(
                payload: JsonObject,
                boardId: String,
                cacheFile: File,
                allowedAssets: Set<String>?,
                widthPx: Int,
                maxPixels: Int,
            ): BoardLongPngResult? = null
        }

        val initialEdit = BoardSnapshot().apply(
            listOf(
                BoardOp.PanelAdd(
                    id = "status",
                    title = "Status",
                    type = BoardPanelType.COMPONENT,
                    content = """{"type":"text","text":"HP"}""",
                    dock = null,
                    index = null,
                    pinned = true,
                    collapsed = false,
                    background = false,
                    bare = false,
                    dockOnly = false,
                    tray = false,
                )
            )
        ) { error("missing blob") }

        val draft = BoardAgent.Draft(
            base = initialEdit.snapshot,
            blobs = initialEdit.newBlobs,
            boardId = "board-e1",
            previewRenderer = fakeRenderer,
        )
        val stagedName = draft.stageAsset("png", samplePngBytes())
        val tool = draft.tools.firstOrNull { it.name == BoardAgent.PREVIEW_SNAPSHOT }
        assertNotNull("board_preview_snapshot must be registered when previewRenderer != null", tool)

        // 1st call: mode="dock", panelIds=["status"]
        val res1 = tool!!.execute(
            buildJsonObject {
                put("mode", "dock")
                putJsonArray("panelIds") { add(JsonPrimitive("status")) }
            }
        )
        assertEquals(1, capturedRequests.size)
        assertEquals("board-e1", capturedRequests[0].boardId)
        assertEquals("dock", capturedRequests[0].mode)
        assertEquals(listOf("status"), capturedRequests[0].panelIds)
        assertFalse("P0-1: remote visual self-check must always use revealHidden=false", capturedRequests[0].revealHidden)
        assertTrue("staged assets must be forwarded to renderer", stagedName in capturedRequests[0].stagedAssets)
        assertTrue(res1.any { it is UIMessagePart.Text && it.text.contains("360×512") && it.text.contains("1/2") })
        assertTrue(res1.any { it is UIMessagePart.Image && it.url.startsWith("data:image/jpeg;base64,") })

        // 2nd call: invalid mode falls back to "focus", no panelIds -> null
        val res2 = tool.execute(buildJsonObject { put("mode", "bogus") })
        assertEquals(2, capturedRequests.size)
        assertEquals("focus", capturedRequests[1].mode)
        assertNull(capturedRequests[1].panelIds)
        assertFalse(capturedRequests[1].revealHidden)
        assertTrue(res2.any { it is UIMessagePart.Text && it.text.contains("仅展示顶部区域") && it.text.contains("2/2") })

        // 3rd call: rejected with readable Chinese quota notice WITHOUT invoking renderer
        val res3 = tool.execute(buildJsonObject {})
        assertEquals("Renderer must NOT be invoked on 3rd call", 2, capturedRequests.size)
        assertEquals(1, res3.size)
        val quotaText = (res3.single() as UIMessagePart.Text).text
        assertTrue("Expected Chinese quota notice, got: $quotaText", quotaText.contains("上限") && quotaText.contains("2"))
    }

    @Test
    fun `E1 BoardReachableAssets enforces player anti-spoiler whitelist and includes GM assets when revealed`() {
        val mapJson = buildFoggedMapContent()
        val edit = BoardSnapshot().apply(
            listOf(
                BoardOp.PanelAdd(
                    id = "scene",
                    title = "Scene",
                    type = BoardPanelType.COMPONENT,
                    content = """{"type":"image","src":"asset:panel-banner.png"}""",
                    dock = null,
                    index = null,
                    pinned = false,
                    collapsed = false,
                    background = false,
                    bare = false,
                    dockOnly = false,
                    tray = false,
                ),
                BoardOp.PanelAdd(
                    id = "map_main",
                    title = "Dungeon",
                    type = BoardPanelType.COMPONENT,
                    content = mapJson,
                    dock = null,
                    index = null,
                    pinned = false,
                    collapsed = false,
                    background = false,
                    bare = false,
                    dockOnly = false,
                    tray = false,
                ),
                BoardOp.PanelAdd(
                    id = "free_gm",
                    title = "GM Script",
                    type = BoardPanelType.FREE,
                    content = """<img src="asset:free-html.png"><script>board.asset("free-js.png")</script>""",
                    dock = null,
                    index = null,
                    pinned = false,
                    collapsed = false,
                    background = false,
                    bare = false,
                    dockOnly = false,
                    tray = false,
                ),
                BoardOp.StateSet(
                    buildJsonObject {
                        putJsonObject("_entities") {
                            putJsonObject("hero") {
                                put("name", "Hero")
                                put("avatar", "asset:hero-avatar.png")
                            }
                            putJsonObject("spy") {
                                put("name", "Secret Spy")
                                put("hidden", true)
                                put("avatar", "asset:hidden-spy.png")
                            }
                            putJsonObject("lurker") {
                                put("name", "Fog Lurker")
                                put("avatar", "asset:fog-lurker.png")
                            }
                        }
                        putJsonObject("_map_units") {
                            putJsonObject("map_main") {
                                putJsonArray("markers") {
                                    add(buildJsonObject {
                                        put("id", "u_vis")
                                        put("layer", "L1")
                                        put("entityId", "hero")
                                        put("col", 0)
                                        put("row", 0)
                                        put("icon", "asset:vis-unit.png")
                                    })
                                    add(buildJsonObject {
                                        put("id", "u_fog")
                                        put("layer", "L1")
                                        put("entityId", "lurker")
                                        put("col", 3)
                                        put("row", 3)
                                        put("icon", "asset:fog-unit.png")
                                    })
                                }
                            }
                        }
                        put("secret", "asset:secret-key.png")
                    }
                ),
            )
        ) { error("missing blob") }

        val playerAssets = BoardReachableAssets.collectReferencedAssetNames(
            snapshot = edit.snapshot,
            blobs = edit.newBlobs,
            revealHidden = false,
        )
        assertTrue("visible panel asset must be included", "panel-banner.png" in playerAssets)
        assertTrue("visible entity avatar must be included", "hero-avatar.png" in playerAssets)
        assertTrue("visible map marker asset must be included", "vis-marker.png" in playerAssets)
        assertTrue("visible map unit asset must be included", "vis-unit.png" in playerAssets)

        assertFalse("hidden entity avatar must be excluded in player view", "hidden-spy.png" in playerAssets)
        assertFalse("fogged unit asset must be excluded in player view", "fog-unit.png" in playerAssets)
        assertFalse("fogged marker asset must be excluded in player view", "fog-marker.png" in playerAssets)
        assertFalse("FREE panel HTML asset must be excluded in player view", "free-html.png" in playerAssets)
        assertFalse("FREE panel board.asset() call must be excluded in player view", "free-js.png" in playerAssets)
        assertFalse("secret state key asset must be excluded in player view", "secret-key.png" in playerAssets)

        val gmAssets = BoardReachableAssets.collectReferencedAssetNames(
            snapshot = edit.snapshot,
            blobs = edit.newBlobs,
            revealHidden = true,
        )
        assertTrue("GM view includes hidden entity avatar", "hidden-spy.png" in gmAssets)
        assertTrue("GM view includes fogged unit asset", "fog-unit.png" in gmAssets)
        assertTrue("GM view includes FREE HTML asset", "free-html.png" in gmAssets)
        assertTrue("GM view includes FREE board.asset() call", "free-js.png" in gmAssets)
    }

    // =========================================================================
    // E2: BoardPreviewSamples + BoardRepository.commitOnHead
    // =========================================================================

    @Test
    fun `E2 BoardPreviewSamples compiles all 35 presets, 6 skins, core-map-v1 icon pack, and blueprints`() = runBlocking {
        val registry = createRegistry()
        val catalog = registry.ensureLoaded()
        assertEquals("Expected 35 built-in presets", 35, catalog.presets.size)
        assertEquals("Expected 6 built-in skins", 6, catalog.skins.size)

        for ((id, reg) in catalog.presets) {
            val sample = BoardPreviewSamples.forPreset(reg.spec, registry.registeredModuleIds, Locale.SIMPLIFIED_CHINESE)
            assertNull("Preset $id failed to compile preview sample: ${sample.error}", sample.error)
            assertTrue("Preset $id preview must have >=1 panel", sample.snapshot.panels.isNotEmpty())
            assertTrue("Preset $id preview must have >=1 blob", sample.blobs.isNotEmpty())
            val payload = BoardPreviewSamples.buildPreviewPayload(
                sample = sample,
                mode = sample.defaultMode,
                vars = mapOf("--rk-bg" to "#111111"),
                labels = mapOf("empty" to "Empty"),
            )
            assertEquals(BoardPreviewSamples.PREVIEW_BOARD_ID, payload["boardId"]?.jsonPrimitive?.content)
            assertTrue("Preset $id payload panels must be non-empty", payload["panels"]!!.jsonArray.isNotEmpty())
        }

        for ((id, reg) in catalog.skins) {
            val sample = BoardPreviewSamples.forSkin(reg.spec, Locale.ENGLISH)
            assertNull("Skin $id sample should have no error", sample.error)
            assertTrue(sample.snapshot.panels.isNotEmpty())
            assertEquals(id, sample.snapshot.theme["skinId"]?.jsonPrimitive?.content)
            val allBodies = sample.blobs.values.joinToString("\n")
            assertTrue("Skin $id showcase should use supported bar node", allBodies.contains("\"type\":\"bar\""))
            assertFalse("Skin $id showcase must not use unknown progress node", allBodies.contains("\"type\":\"progress\""))
            val payload = BoardPreviewSamples.buildPreviewPayload(sample, "focus", emptyMap(), emptyMap())
            assertTrue(payload["panels"]!!.jsonArray.isNotEmpty())
        }

        val coreIcons = catalog.iconPacks.getValue("core-map-v1").spec
        val iconSample = BoardPreviewSamples.forIconPack(coreIcons, Locale.ENGLISH)
        assertNull(iconSample.error)
        assertEquals(1, iconSample.snapshot.panels.size)
        assertTrue(iconSample.blobs.values.single().contains("core-map-v1/"))

        val bp = BoardBlueprintSpec(
            id = "bp.preview_test",
            name = "Preview BP",
            ops = buildJsonArray {
                add(buildJsonObject {
                    put("op", "panel.add")
                    put("id", "intro")
                    put("title", "Intro")
                    put("type", "component")
                    put("content", """{"type":"text","text":"Hello"}""")
                })
            },
        )
        val bpSample = BoardPreviewSamples.forBlueprint(bp, Locale.ENGLISH)
        assertNull(bpSample.error)
        assertEquals(1, bpSample.snapshot.panels.size)
        val bpPayload = BoardPreviewSamples.buildPreviewPayload(bpSample, "focus", emptyMap(), emptyMap())
        assertEquals(1, bpPayload["panels"]!!.jsonArray.size)
    }

    @Test
    fun `E2 buildSafeApplyPlan handles skin merge, preset panelId collision, and blueprint lock or state conflicts`() = runBlocking {
        val registry = createRegistry()
        val catalog = registry.ensureLoaded()
        val firstSkin = catalog.skins.values.first().spec
        val firstPreset = catalog.presets.values.first().spec

        // 1. Skin applies via ThemeMerge(skinId) without touching existing state or theme fields
        val baseEdit = BoardSnapshot().apply(
            listOf(
                BoardOp.ThemeSet(buildJsonObject { put("accent", "#FF0000") }),
                BoardOp.StateSet(buildJsonObject { put("gold", 42) }),
                BoardOp.PanelAdd(
                    id = firstPreset.id.substringAfterLast('.'),
                    title = "Existing Panel",
                    type = BoardPanelType.COMPONENT,
                    content = """{"type":"text","text":"keep me"}""",
                    dock = null,
                    index = null,
                    pinned = false,
                    collapsed = false,
                    background = false,
                    bare = false,
                    dockOnly = false,
                    tray = false,
                    userLocked = true,
                ),
                BoardOp.PanelAdd(
                    id = "locked_map",
                    title = "Locked Map",
                    type = BoardPanelType.COMPONENT,
                    content = buildFoggedMapContent(terrainLocked = true),
                    dock = null,
                    index = null,
                    pinned = false,
                    collapsed = false,
                    background = false,
                    bare = false,
                    dockOnly = false,
                    tray = false,
                ),
            )
        ) { error("missing blob") }

        val skinPlan = BoardPreviewSamples.buildSafeApplyPlan(
            targetSnapshot = baseEdit.snapshot,
            targetBlobs = baseEdit.newBlobs,
            target = BoardApplyTarget.Skin(firstSkin),
        )
        assertFalse(skinPlan.requiresNewBoard)
        assertEquals(1, skinPlan.ops.size)
        val themeMerge = skinPlan.ops.single() as BoardOp.ThemeMerge
        assertEquals(firstSkin.id, themeMerge.patch["skinId"]?.jsonPrimitive?.content)

        // 2. Preset allocates unique panelId (-2) on collision and does NOT overwrite state
        val presetPlan = BoardPreviewSamples.buildSafeApplyPlan(
            targetSnapshot = baseEdit.snapshot,
            targetBlobs = baseEdit.newBlobs,
            target = BoardApplyTarget.Preset(firstPreset),
        )
        assertFalse(presetPlan.requiresNewBoard)
        val expectedBase = firstPreset.id.substringAfterLast('.')
        assertEquals("$expectedBase-2", presetPlan.allocatedPanelId)
        assertTrue(presetPlan.ops.single() is BoardOp.PanelAdd)
        assertEquals("$expectedBase-2", (presetPlan.ops.single() as BoardOp.PanelAdd).id)
        val afterPreset = baseEdit.snapshot.apply(presetPlan.ops) { baseEdit.newBlobs.getValue(it) }
        assertEquals(JsonPrimitive(42), afterPreset.snapshot.state["gold"])

        // 3. Blueprint with userLocked collision, terrainLocked collision, and destructive state.set
        val conflictingBp = BoardBlueprintSpec(
            id = "bp.conflict",
            name = "Conflict BP",
            ops = buildJsonArray {
                add(buildJsonObject {
                    put("op", "state.set")
                    putJsonObject("value") { put("wiped", true) }
                })
                add(buildJsonObject {
                    put("op", "panel.add")
                    put("id", expectedBase)
                    put("title", "Overwrite Locked")
                    put("type", "component")
                    put("content", """{"type":"text","text":"x"}""")
                })
                add(buildJsonObject {
                    put("op", "panel.set")
                    put("id", "locked_map")
                    put("title", "Tampered Map")
                })
            },
        )
        val bpPlan = BoardPreviewSamples.buildSafeApplyPlan(
            targetSnapshot = baseEdit.snapshot,
            targetBlobs = baseEdit.newBlobs,
            target = BoardApplyTarget.Blueprint(conflictingBp),
        )
        assertTrue("Destructive/locked blueprint must require new board", bpPlan.requiresNewBoard)
        assertTrue(bpPlan.ops.isEmpty())
        assertTrue(bpPlan.conflictReasons.any { it.contains("state.set") })
        assertTrue(bpPlan.conflictReasons.any { it.contains("userLocked") })
        assertTrue(bpPlan.conflictReasons.any { it.contains("locked_map") })
    }

    @Test
    fun `E2 BoardRepository commitOnHead merges on latest head and detects stale expectedHeadRevisionId`() = runBlocking {
        val (_, repo) = newRepo()
        val board = repo.createBoard("Persistent Board", BoardKind.PERSISTENT)
        val rev1 = repo.commit(
            boardId = board.id,
            base = null,
            conversationId = null,
            anchorMessageId = null,
            source = BoardRevisionSource.USER,
            ops = listOf(BoardOp.StateMerge(buildJsonObject { put("hp", 90) })),
        )

        // Missing board
        assertEquals(
            CommitOnHeadResult.BoardNotFound,
            repo.commitOnHead("no-such-board", BoardRevisionSource.USER) { _, _, _ -> emptyList() },
        )

        // No-op returns NoOp without adding revision
        assertEquals(
            CommitOnHeadResult.NoOp,
            repo.commitOnHead(board.id, BoardRevisionSource.USER, expectedHeadRevisionId = rev1.id) { _, _, _ -> null },
        )

        // Commit on head preserves existing state (never starts from empty)
        val res2 = repo.commitOnHead(board.id, BoardRevisionSource.USER, expectedHeadRevisionId = rev1.id) { headId, snap, _ ->
            assertEquals(rev1.id, headId)
            assertEquals(JsonPrimitive(90), snap.state["hp"])
            listOf(BoardOp.ThemeMerge(buildJsonObject { put("skinId", "skin.minimal") }))
        }
        assertTrue(res2 is CommitOnHeadResult.Committed)
        val rev2 = (res2 as CommitOnHeadResult.Committed).revision
        assertEquals(rev1.id, rev2.parentRevisionId)
        val snap2 = rev2.toSnapshot()
        assertEquals(JsonPrimitive(90), snap2.state["hp"])
        assertEquals(JsonPrimitive("skin.minimal"), snap2.theme["skinId"])

        // Stale expectedHeadRevisionId rejected with HeadChanged
        val stale = repo.commitOnHead(board.id, BoardRevisionSource.USER, expectedHeadRevisionId = rev1.id) { _, _, _ ->
            listOf(BoardOp.StateMerge(buildJsonObject { put("hp", 1) }))
        }
        assertEquals(CommitOnHeadResult.HeadChanged(rev2.id), stale)
    }

    // =========================================================================
    // E3: BoardCharacterPackBridge + BoardRepository.createConversationBoardFromBundle
    // =========================================================================

    @Test
    fun `E3 attach, extract, remove roundtrip, 1_5 MiB cap, malformed safety, and untruncated Q10 scripts`() = runBlocking {
        val registry = createRegistry()
        registry.ensureLoaded()
        val longScript = "<script>window.board.onState(function(s){/* ${"X".repeat(600)} */});</script>"
        val edit = BoardSnapshot().apply(
            listOf(
                BoardOp.PanelAdd(
                    id = "script_panel",
                    title = "Custom Widget",
                    type = BoardPanelType.FREE,
                    content = "<div>Widget</div>$longScript",
                    dock = null,
                    index = null,
                    pinned = false,
                    collapsed = false,
                    background = false,
                    bare = false,
                    dockOnly = false,
                    tray = false,
                )
            )
        ) { error("missing") }

        val packJson = BoardPackCodec.exportBoard(
            boardName = "Tavern Companion",
            guide = "Keep score",
            snapshot = edit.snapshot,
            blobs = edit.newBlobs,
            embeddedAssets = mapOf("badge.png" to samplePngDataUri()),
        )

        val card = emptyCharacterCard("Lyra")
        val attached = BoardCharacterPackBridge.attachBoardPack(card, packJson)
        assertTrue(BoardCharacterPackBridge.EXTENSION_KEY in attached.extensions)

        val extracted = BoardCharacterPackBridge.extractBundledPack(attached, registry)
        assertNotNull(extracted)
        assertEquals("Tavern Companion", extracted!!.packName)
        assertEquals(1, extracted.panelCount)
        assertEquals(1, extracted.assetCount)
        assertTrue("Scripted pack must set containsCustomScript=true", extracted.containsCustomScript)
        assertTrue(
            "Q10 scriptSnippets must contain full untruncated script source",
            extracted.scriptSnippets.any { it.contains(longScript) },
        )

        // Remove roundtrip
        val removed = BoardCharacterPackBridge.removeBoardPack(attached)
        assertFalse(BoardCharacterPackBridge.EXTENSION_KEY in removed.extensions)
        assertNull(BoardCharacterPackBridge.extractBundledPack(removed, registry))

        // Enforce 1.5 MiB cap on attach
        val hugePack = """{"id":"huge","name":"Huge","blueprints":[{"id":"b1","name":"B","ops":[],"guide":"${"A".repeat(BoardCharacterPackBridge.MAX_BUNDLED_PACK_BYTES + 128)}"}]}"""
        var capThrown = false
        try {
            BoardCharacterPackBridge.attachBoardPack(card, hugePack)
        } catch (_: BoardPackException) {
            capThrown = true
        }
        assertTrue("attachBoardPack must reject packs exceeding 1.5 MiB", capThrown)

        // Malformed / oversized / zero-blueprint extension -> extractBundledPack returns null safely
        val malformedCard = card.withExtension(
            BoardCharacterPackBridge.EXTENSION_KEY,
            buildJsonObject { put("not_a_pack", true) },
        )
        assertNull(BoardCharacterPackBridge.extractBundledPack(malformedCard, registry))

        val oversizedCard = card.withExtension(
            BoardCharacterPackBridge.EXTENSION_KEY,
            buildJsonObject { put("padding", "Z".repeat(BoardCharacterPackBridge.MAX_BUNDLED_PACK_BYTES + 1024)) },
        )
        assertNull(BoardCharacterPackBridge.extractBundledPack(oversizedCard, registry))
    }

    @Test
    fun `E3 player-safe export strips hidden entities, fogged units, and unreachable assets`() = runBlocking {
        val (_, repo) = newRepo()
        val registry = createRegistry()
        registry.ensureLoaded()
        val board = repo.createBoard("Adventure Board", BoardKind.PERSISTENT)

        // Write 4 images to disk: visible hero, hidden spy, fogged unit, orphan unused file
        repo.putAsset(board.id, "hero.png", samplePngBytes())
        repo.putAsset(board.id, "spy.png", samplePngBytes())
        repo.putAsset(board.id, "fog-unit.png", samplePngBytes())
        repo.putAsset(board.id, "orphan-old.png", samplePngBytes())
        repo.putAsset(board.id, "vis-marker.png", samplePngBytes())
        repo.putAsset(board.id, "fog-marker.png", samplePngBytes())

        repo.commit(
            boardId = board.id,
            base = null,
            conversationId = null,
            anchorMessageId = null,
            source = BoardRevisionSource.USER,
            ops = listOf(
                BoardOp.PanelAdd(
                    id = "map_main",
                    title = "Dungeon",
                    type = BoardPanelType.COMPONENT,
                    content = buildFoggedMapContent(),
                    dock = null,
                    index = null,
                    pinned = false,
                    collapsed = false,
                    background = false,
                    bare = false,
                    dockOnly = false,
                    tray = false,
                ),
                BoardOp.StateSet(
                    buildJsonObject {
                        putJsonObject("_entities") {
                            putJsonObject("hero") {
                                put("name", "Hero")
                                put("avatar", "asset:hero.png")
                            }
                            putJsonObject("spy") {
                                put("name", "Hidden Spy")
                                put("hidden", true)
                                put("avatar", "asset:spy.png")
                            }
                        }
                        putJsonObject("_map_units") {
                            putJsonObject("map_main") {
                                putJsonArray("markers") {
                                    add(buildJsonObject {
                                        put("id", "u_fog")
                                        put("layer", "L1")
                                        put("col", 3)
                                        put("row", 3)
                                        put("icon", "asset:fog-unit.png")
                                    })
                                }
                            }
                        }
                    }
                ),
            ),
        )

        val playerPackJson = BoardCharacterPackBridge.exportBoardPackForCard(
            boardId = board.id,
            includeGmSecrets = false,
            repository = repo,
            registry = registry,
        ).getOrThrow()

        assertTrue("player export includes visible hero avatar", playerPackJson.contains("hero.png"))
        assertTrue("player export includes visible marker asset", playerPackJson.contains("vis-marker.png"))
        assertFalse("player export must exclude hidden spy entity & avatar", playerPackJson.contains("spy.png"))
        assertFalse("player export must exclude hidden spy name", playerPackJson.contains("Hidden Spy"))
        assertFalse("player export must exclude fogged unit asset", playerPackJson.contains("fog-unit.png"))
        assertFalse("player export must exclude fogged marker asset", playerPackJson.contains("fog-marker.png"))
        assertFalse("player export must exclude orphan disk file", playerPackJson.contains("orphan-old.png"))

        val gmPackJson = BoardCharacterPackBridge.exportBoardPackForCard(
            boardId = board.id,
            includeGmSecrets = true,
            repository = repo,
            registry = registry,
        ).getOrThrow()
        assertTrue("GM export preserves hidden spy", gmPackJson.contains("spy.png"))
        assertTrue("GM export preserves fogged unit", gmPackJson.contains("fog-unit.png"))
        assertFalse("Even GM export only bundles reachable assets (no orphan files)", gmPackJson.contains("orphan-old.png"))
    }

    @Test
    fun `E3 createConversationBoardFromBundle rejects AlreadyBound (own or inherited) and publishes atomically when unbound`() = runBlocking {
        val (dao, repo) = newRepo()
        val ops = listOf(
            BoardOp.PanelAdd(
                id = "overview",
                title = "Overview",
                type = BoardPanelType.COMPONENT,
                content = """{"type":"image","src":"asset:cover.png"}""",
                dock = null,
                index = null,
                pinned = false,
                collapsed = false,
                background = false,
                bare = false,
                dockOnly = false,
                tray = false,
            ),
            BoardOp.StateMerge(buildJsonObject { put("turn", 1) }),
        )
        val assets = mapOf("cover.png" to samplePngBytes())

        // 1. Conversation already bound -> AlreadyBound
        val existingConvBoard = repo.createBoard("Existing", BoardKind.CONVERSATION, ownerConversationId = "conv-bound")
        val boundRes = repo.createConversationBoardFromBundle(
            conversationId = "conv-bound",
            assistantId = null,
            name = "New Bundle",
            settings = BoardSettings(),
            ops = ops,
            assets = assets,
        )
        assertEquals(BundlePublishResult.AlreadyBound(existingConvBoard.id), boundRes)

        // 2. Inherited assistant board -> AlreadyBound
        val assistantBoard = repo.createBoard("Assistant Board", BoardKind.PERSISTENT)
        dao.upsertAssistantBinding(BoardAssistantBindingEntity("asst-1", assistantBoard.id))
        val inheritedRes = repo.createConversationBoardFromBundle(
            conversationId = "conv-new-with-asst",
            assistantId = "asst-1",
            name = "New Bundle",
            settings = BoardSettings(),
            ops = ops,
            assets = assets,
        )
        assertEquals(BundlePublishResult.AlreadyBound(assistantBoard.id), inheritedRes)

        // 3. Unbound -> atomic publish of board + revision + blobs + binding + session + staged assets
        val created = repo.createConversationBoardFromBundle(
            conversationId = "conv-fresh",
            assistantId = "asst-without-board",
            name = "Bundled Campaign",
            settings = BoardSettings(instructions = "Track clues"),
            ops = ops,
            assets = assets,
        )
        assertTrue(created is BundlePublishResult.Created)
        val pub = created as BundlePublishResult.Created
        val createdRev = pub.revision
        assertNotNull(createdRev)
        assertEquals(createdRev!!.id, pub.board.headRevisionId)
        assertEquals(pub.board.id, dao.getConversationBinding("conv-fresh")?.boardId)
        assertEquals(createdRev.id, dao.getSession(pub.board.id, "conv-fresh")?.baseRevisionId)
        val stagedFile = repo.assetFile(pub.board.id, "cover.png")
        assertNotNull("Staged asset must be present on disk", stagedFile)
        assertTrue(stagedFile!!.readBytes().contentEquals(samplePngBytes()))
    }

    // =========================================================================
    // E4: BoardAssetManagementPort + BoardAssetAdapter + ManagementRuntime Q10
    // =========================================================================

    private class E4Fixture(tempDir: File, assetsRoot: File) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val mutation = MutationRuntime(File(tempDir, "mutation"), File(tempDir, "restore.marker"))
        val dataStore = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(tempDir, "settings.preferences_pb") },
        )
        val settings = SettingsStore.forTesting(dataStore, mutation, scope)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val room = FakeManagementRoom { mutation.epochs.epoch(MutationDomain.ROOM_CONVERSATION) }
        val filesRoot = File(tempDir, "files").also { File(it, "skills").mkdirs() }
        val registry = BoardPresetRegistry(
            assetSource = FileBoardAssetSource(assetsRoot),
            userRoot = File(filesRoot, "board"),
            modules = BoardModules.BUILTIN,
        )
        val boardAssetPort = BoardAssetManagementPort(
            presetRegistry = registry,
            receiptsDir = File(tempDir, "management/receipts/board-assets"),
            epochProvider = { mutation.epochs.epoch(MutationDomain.SKILLS_FILES) },
        )
        val runtime = ManagementRuntime(
            root = File(tempDir, "management"),
            settingsStore = settings,
            mutationRuntime = mutation,
            roomBackend = room,
            skillsBackend = AppSkillsBackend(filesRoot, File(tempDir, "management/receipts/files"), mutation),
            cipher = AesGcmPayloadCipher { key },
            mutationAccepted = { true },
            definitionVersion = { 1 },
            boardAssetPort = boardAssetPort,
        )
        val readDomain = CreatorReadDomain(
            json = JsonInstant,
            settingsProvider = { Settings() },
            assistantRegistry = AssistantRegistry(),
            managementRead = { runtime.readPort },
            boardAssetPort = boardAssetPort,
        )
        val source = Provenance("sess-e4", "run-1", "call-1")

        suspend fun approve(proposalId: String) = runtime.review(proposalId).second.let { runtime.approveAndApply(it) }
        fun close() { scope.cancel() }
    }

    private fun validUserPresetSpec(id: String, name: String = "My Card", text: String = "Hello"): JsonObject =
        buildJsonObject {
            put("id", id)
            put("name", name)
            put("category", "card")
            put("description", "Custom user preset")
            putJsonObject("template") {
                put("type", "text")
                put("text", text)
            }
        }

    private fun scriptedUserPresetSpec(id: String, scriptBody: String = "console.log('hi')"): JsonObject =
        buildJsonObject {
            put("id", id)
            put("name", "Scripted Panel")
            put("category", "card")
            putJsonObject("panelDefaults") {
                put("type", "FREE")
            }
            put("template", "<div>Custom</div><script>$scriptBody</script>")
        }

    private fun validUserSkinSpec(id: String, name: String = "Ocean Skin"): JsonObject =
        buildJsonObject {
            put("id", id)
            put("name", name)
            put("description", "Calm ocean tones")
            putJsonObject("modes") {
                putJsonObject("light") {
                    put("--rk-accent", "#0284C7")
                }
            }
        }

    private fun scriptedUserBlueprintSpec(id: String, scriptBody: String = "board.report('ping')"): JsonObject =
        buildJsonObject {
            put("id", id)
            put("name", "Scripted BP")
            putJsonArray("ops") {
                add(buildJsonObject {
                    put("op", "panel.add")
                    put("id", "script_bp_panel")
                    put("title", "Scripted")
                    put("type", "free")
                    put("content", "<div>BP</div><script>$scriptBody</script>")
                })
            }
        }

    @Test
    fun `E4 CreatorReadDomain lists and reads built-in and user presets, skins, and blueprints`() = runBlocking {
        val fx = E4Fixture(tempFolder.newFolder("e4-read"), assetsRoot())
        try {
            // Create one user skin via runtime
            val createSkin = fx.runtime.preview(
                BoardAssetCommand.Create(BoardAssetKind.SKIN, validUserSkinSpec("skin.user_ocean")),
                fx.source,
            )
            assertEquals(ProposalStatus.APPLIED, fx.approve(createSkin.proposalId).status)

            val presetList = fx.readDomain.list(CreatorListObjectsInput(kind = "BOARD_PRESET", pageSize = 100))
                as CreatorReadDomain.ReadResult.Ok
            assertEquals(35, presetList.output.items.size)

            val skinList = fx.readDomain.list(CreatorListObjectsInput(kind = "BOARD_SKIN", pageSize = 100))
                as CreatorReadDomain.ReadResult.Ok
            assertEquals(7, skinList.output.items.size)
            assertTrue(skinList.output.items.any { it.id == "skin.user_ocean" })

            val skinRead = fx.readDomain.read(CreatorObjectKind.BOARD_SKIN, "skin.user_ocean")
                as CreatorReadDomain.DetailResult.Ok
            assertTrue(skinRead.output.contentJson.toString().contains("Ocean Skin"))

            val bpList = fx.readDomain.list(CreatorListObjectsInput(kind = "BOARD_BLUEPRINT", pageSize = 100))
                as CreatorReadDomain.ReadResult.Ok
            assertNotNull(bpList.output.items)
        } finally {
            fx.close()
        }
    }

    @Test
    fun `E4 BoardAssetAdapter create, patch with re-scan, delete, built-in protection, derived copy, and byte-exact Undo`() = runBlocking {
        val fx = E4Fixture(tempFolder.newFolder("e4-crud"), assetsRoot())
        try {
            // 1. Create user preset
            val pCreate = fx.runtime.preview(
                BoardAssetCommand.Create(BoardAssetKind.PRESET, validUserPresetSpec("card.user_alpha", "Alpha V1", "Original Text")),
                fx.source,
            )
            assertEquals(RiskLevel.MEDIUM, pCreate.risk)
            assertFalse(pCreate.requiresEnhancedConfirm)
            val appliedCreate = fx.approve(pCreate.proposalId)
            assertEquals(ProposalStatus.APPLIED, appliedCreate.status)

            val diskFile = File(fx.filesRoot, "board/presets/card.user_alpha.json")
            assertTrue("Canonical single-item <id>.json must exist", diskFile.isFile)
            val v1Bytes = diskFile.readBytes()

            // 2. Patch user preset (non-scripted) -> merges & updates disk + registry
            val pPatch = fx.runtime.preview(
                BoardAssetCommand.Patch(
                    assetKind = BoardAssetKind.PRESET,
                    targetId = "card.user_alpha",
                    patch = buildJsonObject {
                        put("name", "Alpha V2")
                        putJsonObject("template") { put("text", "Updated Text") }
                    },
                ),
                fx.source,
            )
            val appliedPatch = fx.approve(pPatch.proposalId)
            assertEquals(ProposalStatus.APPLIED, appliedPatch.status)
            assertEquals("Alpha V2", fx.registry.catalog.value.presets["card.user_alpha"]?.spec?.name)
            val v2Bytes = diskFile.readBytes()
            assertFalse(v1Bytes.contentEquals(v2Bytes))

            // 3. Byte-exact Undo of Patch restores exact v1Bytes!
            val undoPatchProposal = fx.runtime.previewUndo(appliedPatch, fx.source)
            assertNotNull("previewUndo must produce an Undo proposal for Patch", undoPatchProposal)
            assertEquals(ProposalStatus.APPLIED, fx.approve(undoPatchProposal!!.proposalId).status)
            assertTrue("Undo of Patch must restore exact prior bytes", diskFile.readBytes().contentEquals(v1Bytes))
            assertEquals("Alpha V1", fx.registry.catalog.value.presets["card.user_alpha"]?.spec?.name)

            // 4. Delete user preset + Undo Delete restores exact v1Bytes!
            val pDelete = fx.runtime.preview(
                BoardAssetCommand.Delete(BoardAssetKind.PRESET, "card.user_alpha"),
                fx.source,
            )
            val appliedDelete = fx.approve(pDelete.proposalId)
            assertEquals(ProposalStatus.APPLIED, appliedDelete.status)
            assertFalse("Deleted user preset file must be removed", diskFile.exists())
            assertNull(fx.registry.catalog.value.presets["card.user_alpha"])

            val undoDeleteProposal = fx.runtime.previewUndo(appliedDelete, fx.source)
            assertNotNull("previewUndo must produce an Undo proposal for Delete", undoDeleteProposal)
            assertEquals(ProposalStatus.APPLIED, fx.approve(undoDeleteProposal!!.proposalId).status)
            assertTrue("Undo of Delete must restore exact prior bytes", diskFile.readBytes().contentEquals(v1Bytes))

            // 5. Block deleting built-in preset
            val builtInId = fx.registry.ensureLoaded().presets.keys.first { it != "card.user_alpha" }
            var forbiddenThrown = false
            try {
                fx.runtime.preview(BoardAssetCommand.Delete(BoardAssetKind.PRESET, builtInId), fx.source)
            } catch (e: ProposalServiceError.DomainError) {
                forbiddenThrown = e.errorCode == ProposalErrorCode.FORBIDDEN_FIELD
            }
            assertTrue("Deleting built-in preset must be rejected with FORBIDDEN_FIELD", forbiddenThrown)

            // 6. Patching a built-in derives a new user copy by default (leaving built-in intact)
            val pDerive = fx.runtime.preview(
                BoardAssetCommand.Patch(
                    assetKind = BoardAssetKind.PRESET,
                    targetId = builtInId,
                    patch = buildJsonObject { put("name", "Custom Derived Copy") },
                ),
                fx.source,
            )
            val derivedId = pDerive.hostAssignedIds["preset"]
            assertNotNull("Patching built-in must assign a derived user copy id", derivedId)
            assertFalse(derivedId == builtInId)
            assertEquals(ProposalStatus.APPLIED, fx.approve(pDerive.proposalId).status)
            assertEquals(BoardAssetOrigin.BUILTIN, fx.registry.catalog.value.presets[builtInId]?.origin)
            assertEquals(BoardAssetOrigin.USER, fx.registry.catalog.value.presets[derivedId]?.origin)
        } finally {
            fx.close()
        }
    }

    @Test
    fun `E4 Q10 enforcement marks scripted preset and blueprint HIGH and blocks approveAllAndApply and rebase`() = runBlocking {
        val fx = E4Fixture(tempFolder.newFolder("e4-q10"), assetsRoot())
        try {
            val scriptMarker = "window.board.report('audit-q10-script')"
            val scriptedPreset = fx.runtime.preview(
                BoardAssetCommand.Create(BoardAssetKind.PRESET, scriptedUserPresetSpec("card.scripted_q10", scriptMarker)),
                fx.source,
            )
            assertEquals(RiskLevel.HIGH, scriptedPreset.risk)
            assertTrue("Scripted preset must set requiresEnhancedConfirm=true", scriptedPreset.requiresEnhancedConfirm)
            assertTrue(scriptedPreset.diffSummary.any { it.path == BoardAssetAdapter.Q10_SCRIPT_REVIEW_PATH })
            assertTrue(
                "diffSummary must include full script source",
                scriptedPreset.diffSummary.any { it.after?.contains(scriptMarker) == true },
            )

            val bpMarker = "window.board.report('audit-q10-bp')"
            val scriptedBp = fx.runtime.preview(
                BoardAssetCommand.Create(BoardAssetKind.BLUEPRINT, scriptedUserBlueprintSpec("bp.scripted_q10", bpMarker)),
                fx.source,
            )
            assertEquals(RiskLevel.HIGH, scriptedBp.risk)
            assertTrue("Scripted blueprint must set requiresEnhancedConfirm=true", scriptedBp.requiresEnhancedConfirm)
            assertTrue(scriptedBp.diffSummary.any { it.path == BoardAssetAdapter.Q10_SCRIPT_REVIEW_PATH })
            assertTrue(scriptedBp.diffSummary.any { it.after?.contains(bpMarker) == true })

            // Also create a clean (non-scripted) preset in the same session to verify batch approve handles both
            val cleanPreset = fx.runtime.preview(
                BoardAssetCommand.Create(BoardAssetKind.PRESET, validUserPresetSpec("card.clean_batch", "Clean Batch")),
                fx.source,
            )
            // And a 2nd clean preset planned from the same base (will require rebase inside approveAllAndApply!)
            val cleanPreset2 = fx.runtime.preview(
                BoardAssetCommand.Create(BoardAssetKind.PRESET, validUserPresetSpec("card.clean_batch_2", "Clean Batch 2")),
                fx.source,
            )

            // approveAllAndApply must REFUSE scripted proposals while applying clean ones (including rebased cleanPreset2)
            val batchResults = fx.runtime.approveAllAndApply(fx.source.sessionId)
            val failures = batchResults.filter { it.isFailure }
            assertEquals("Both scripted proposals must fail silent batch approval", 2, failures.size)
            assertTrue(
                failures.all { it.exceptionOrNull()?.message?.contains("custom script") == true }
            )
            // Scripted proposals must NOT have been written to disk
            assertFalse(File(fx.filesRoot, "board/presets/card.scripted_q10.json").exists())
            assertFalse(File(fx.filesRoot, "board/blueprints/bp.scripted_q10.json").exists())
            // Clean proposals applied cleanly (including rebased 2nd one)
            assertTrue(File(fx.filesRoot, "board/presets/card.clean_batch.json").isFile)
            assertTrue(File(fx.filesRoot, "board/presets/card.clean_batch_2.json").isFile)

            // Test rebaseAndApply Q10 guard directly:
            // Create a user preset, plan a Patch that adds a script? No — plan a Patch on clean_batch that
            // replaces with scripted content -> already caught at preview time!
            val pPatchToScript = fx.runtime.preview(
                BoardAssetCommand.Patch(
                    assetKind = BoardAssetKind.PRESET,
                    targetId = "card.clean_batch",
                    patch = buildJsonObject {
                        putJsonObject("panelDefaults") { put("type", "FREE") }
                        put("template", "<script>board.report('patched-script')</script>")
                    },
                ),
                fx.source,
            )
            assertEquals(RiskLevel.HIGH, pPatchToScript.risk)
            assertTrue(pPatchToScript.requiresEnhancedConfirm)
            assertTrue(pPatchToScript.diffSummary.any { it.path == BoardAssetAdapter.Q10_SCRIPT_REVIEW_PATH })
            assertTrue(pPatchToScript.diffSummary.any { it.after?.contains("patched-script") == true })

            // Even if collection moves before batch approve, approveAllAndApply / rebase refuses it!
            val batchResults2 = fx.runtime.approveAllAndApply(fx.source.sessionId)
            assertTrue(batchResults2.any { it.isFailure && it.exceptionOrNull()?.message?.contains("custom script") == true })
            assertFalse(
                "Patched scripted preset must not have been applied by batch approve",
                fx.registry.catalog.value.presets["card.clean_batch"]?.containsCustomScript == true,
            )

            // Explicit individual review + approveAndApply succeeds as intended
            assertEquals(ProposalStatus.APPLIED, fx.approve(pPatchToScript.proposalId).status)
            assertTrue(fx.registry.catalog.value.presets["card.clean_batch"]?.containsCustomScript == true)
        } finally {
            fx.close()
        }
    }

    // =========================================================================
    // E5: BoardMediaGenCoordinator
    // =========================================================================

    @Test
    fun `E5 resolveImageGenTarget honors pinned model, rejects missing pinned without fallback, auto-picks mediagen, falls back to ai`() {
        val openaiMedia = MediaGenerationProviderSetting.OpenAI(
            name = "MediaOpenAI",
            apiKey = "sk-test",
            models = listOf(
                MediaGenerationModel(modelId = "gpt-image-1", kind = MediaKind.IMAGE),
            ),
        )
        val aliyunMedia = MediaGenerationProviderSetting.Aliyun(
            name = "AliyunMedia",
            apiKey = "ak-test",
            models = listOf(
                MediaGenerationModel(modelId = "wan-video", kind = MediaKind.VIDEO),
                MediaGenerationModel(modelId = "qwen-image-3", kind = MediaKind.IMAGE),
            ),
        )
        val aiModel = Model(modelId = "dall-e-3", displayName = "DALL-E 3", type = ModelType.IMAGE)
        val aiProvider = ProviderSetting.OpenAI(
            name = "LegacyOpenAI",
            enabled = true,
            apiKey = "sk-legacy",
            models = listOf(aiModel),
        )
        val fullSettings = Settings(
            providers = listOf(aiProvider),
            imageGenerationModelId = aiModel.id,
            mediaGenerationProviders = listOf(openaiMedia, aliyunMedia),
        )

        // 1. Exact pinned model resolution
        val pinned = resolveImageGenTarget(
            BoardSettings(imageGenProviderId = aliyunMedia.id.toString(), imageGenModelId = "qwen-image-3"),
            fullSettings,
        )
        assertTrue(pinned is MediaGenTargetResolution.MediaGen)
        assertEquals("qwen-image-3", (pinned as MediaGenTargetResolution.MediaGen).model.modelId)

        // 2. ConfiguredModelMissing (NO silent fallback to openaiMedia or aiLegacy!)
        val missing = resolveImageGenTarget(
            BoardSettings(imageGenProviderId = aliyunMedia.id.toString(), imageGenModelId = "deleted-model"),
            fullSettings,
        )
        assertTrue(
            "Missing pinned model must return ConfiguredModelMissing without silent fallback",
            missing is MediaGenTargetResolution.ConfiguredModelMissing,
        )

        // 3. Auto-pick first :mediagen IMAGE model when unpinned
        val autoPicked = resolveImageGenTarget(BoardSettings(), fullSettings)
        assertTrue(autoPicked is MediaGenTargetResolution.MediaGen)
        assertEquals("gpt-image-1", (autoPicked as MediaGenTargetResolution.MediaGen).model.modelId)

        // 4. Fallback to :ai imageGenerationModelId when no :mediagen IMAGE model exists
        val legacyOnlySettings = Settings(
            providers = listOf(aiProvider),
            imageGenerationModelId = aiModel.id,
            mediaGenerationProviders = emptyList(),
        )
        val legacy = resolveImageGenTarget(BoardSettings(), legacyOnlySettings)
        assertTrue(legacy is MediaGenTargetResolution.AiLegacy)
        assertEquals("dall-e-3", (legacy as MediaGenTargetResolution.AiLegacy).model.modelId)

        // 5. NotConfigured when neither exists
        val none = resolveImageGenTarget(BoardSettings(), Settings(providers = emptyList(), mediaGenerationProviders = emptyList()))
        assertTrue(none is MediaGenTargetResolution.NotConfigured)
    }

    @Test
    fun `E5 validateMediaGenDestination allows mediaSlots and visible avatars, rejects hidden, secret, reserved, and whole-object paths`() {
        val state = buildJsonObject {
            putJsonObject("_entities") {
                putJsonObject("hero") {
                    put("name", "Hero")
                    put("avatar", "asset:old.png")
                }
                putJsonObject("villain") {
                    put("name", "Hidden Boss")
                    put("hidden", true)
                    put("avatar", "asset:boss.png")
                }
            }
            putJsonObject("mediaSlots") {
                putJsonObject("scene1") {
                    put("status", "idle")
                    put("src", "asset:prev.png")
                }
            }
        }
        val snapshot = BoardSnapshot(state = state)

        // 1. mediaSlots.<slotId>.src allowed and does NOT overwrite avatar even when entityId is present
        val slotDest = validateMediaGenDestination(
            snapshot = snapshot,
            blobs = emptyMap(),
            revealHidden = false,
            request = BoardMediaGenRequest(slotId = "scene1", entityId = "hero", prompt = "castle"),
        )
        assertNotNull(slotDest)
        assertEquals("mediaSlots.scene1.src", slotDest!!.destinationPath)
        assertEquals("scene1", slotDest.slotId)

        // 2. Explicit visible _entities.<id>.avatar allowed
        val avatarDest = validateMediaGenDestination(
            snapshot = snapshot,
            blobs = emptyMap(),
            revealHidden = false,
            request = BoardMediaGenRequest(targetStatePath = "_entities.hero.avatar", prompt = "portrait"),
        )
        assertNotNull(avatarDest)
        assertEquals("_entities.hero.avatar", avatarDest!!.destinationPath)

        // 3. Reject hidden entity avatar in player view
        assertNull(
            validateMediaGenDestination(
                snapshot, emptyMap(), revealHidden = false,
                BoardMediaGenRequest(targetStatePath = "_entities.villain.avatar", prompt = "boss"),
            )
        )
        // Also reject slot request referencing a hidden entityId
        assertNull(
            validateMediaGenDestination(
                snapshot, emptyMap(), revealHidden = false,
                BoardMediaGenRequest(slotId = "scene1", entityId = "villain", prompt = "boss"),
            )
        )

        // 4. Reject secret keys, reserved JS keys, and whole-object paths
        assertNull(
            validateMediaGenDestination(
                snapshot, emptyMap(), revealHidden = false,
                BoardMediaGenRequest(targetStatePath = "mediaSlots.secret.src", prompt = "x"),
            )
        )
        assertNull(
            validateMediaGenDestination(
                snapshot, emptyMap(), revealHidden = false,
                BoardMediaGenRequest(targetStatePath = "mediaSlots.hidden.src", prompt = "x"),
            )
        )
        assertNull(
            validateMediaGenDestination(
                snapshot, emptyMap(), revealHidden = false,
                BoardMediaGenRequest(targetStatePath = "mediaSlots.hiddenPrompt.src", prompt = "x"),
            )
        )
        assertNull(
            validateMediaGenDestination(
                snapshot, emptyMap(), revealHidden = false,
                BoardMediaGenRequest(targetStatePath = "mediaSlots.__proto__.src", prompt = "x"),
            )
        )
        assertNull(
            validateMediaGenDestination(
                snapshot, emptyMap(), revealHidden = false,
                BoardMediaGenRequest(targetStatePath = "mediaSlots.constructor.src", prompt = "x"),
            )
        )
        assertNull(
            validateMediaGenDestination(
                snapshot, emptyMap(), revealHidden = false,
                BoardMediaGenRequest(targetStatePath = "_entities.hero", prompt = "x"),
            )
        )
        assertNull(
            validateMediaGenDestination(
                snapshot, emptyMap(), revealHidden = false,
                BoardMediaGenRequest(targetStatePath = "mediaSlots.scene1", prompt = "x"),
            )
        )
    }

    @Test
    fun `E5 downloadImageBytesControlled uses configured media credentials and blocks unrelated loopback redirects`() = runBlocking {
        val client = OkHttpClient()
        val payloadBytes = samplePngBytes()

        // Local HTTP server on 127.0.0.1 serving:
        //   /ok -> 200 with payloadBytes (records Authorization header)
        //   /redirect-loopback -> 302 to http://127.0.0.2:80/evil.png (different private/loopback origin)
        val receivedAuthHeaders = CopyOnWriteArrayList<String>()
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val serverThread = thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    sock.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                        val requestLine = reader.readLine().orEmpty()
                        var authHeader = ""
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Authorization:", ignoreCase = true)) {
                                authHeader = line.substringAfter(':').trim()
                            }
                        }
                        if (authHeader.isNotEmpty()) receivedAuthHeaders += authHeader
                        val out = s.getOutputStream()
                        when {
                            requestLine.startsWith("GET /ok ") -> {
                                out.write(
                                    ("HTTP/1.1 200 OK\r\n" +
                                        "Content-Type: image/png\r\n" +
                                        "Content-Length: ${payloadBytes.size}\r\n" +
                                        "Connection: close\r\n\r\n").toByteArray()
                                )
                                out.write(payloadBytes)
                                out.flush()
                            }
                            requestLine.startsWith("GET /redirect-loopback ") -> {
                                out.write(
                                    ("HTTP/1.1 302 Found\r\n" +
                                        "Location: http://127.0.0.2:80/evil.png\r\n" +
                                        "Content-Length: 0\r\n" +
                                        "Connection: close\r\n\r\n").toByteArray()
                                )
                                out.flush()
                            }
                        }
                    }
                }
            }
        }

        try {
            val providerBase = "http://127.0.0.1:$port/v1"
            val provider = MediaGenerationProviderSetting.MiniMax(baseUrl = providerBase, apiKey = "secret-origin-key")

            // 1. Explicitly configured provider origin succeeds and receives auth header
            val downloaded = downloadImageBytesControlled(
                url = "http://127.0.0.1:$port/ok",
                providerBaseUrl = providerBase,
                authHeadersForOrigin = provider::downloadHeaders,
                client = client,
            )
            assertTrue(downloaded.contentEquals(payloadBytes))
            assertTrue(receivedAuthHeaders.contains("Bearer secret-origin-key"))

            // 2. Direct loopback request to non-provider origin is blocked by SSRF guard
            var directBlocked = false
            try {
                downloadImageBytesControlled(
                    url = "http://127.0.0.1:$port/ok",
                    providerBaseUrl = "https://api.openai.com/v1",
                    authHeadersForOrigin = { emptyMap() },
                    client = client,
                )
            } catch (_: SsrfBlockedException) {
                directBlocked = true
            }
            assertTrue("Loopback URL outside configured provider origin must throw SsrfBlockedException", directBlocked)

            // 3. Redirect from the configured provider to an unrelated loopback address is blocked.
            var redirectBlocked = false
            try {
                downloadImageBytesControlled(
                    url = "http://127.0.0.1:$port/redirect-loopback",
                    providerBaseUrl = providerBase,
                    authHeadersForOrigin = provider::downloadHeaders,
                    client = client,
                )
            } catch (_: SsrfBlockedException) {
                redirectBlocked = true
            }
            assertTrue("Redirect to non-provider loopback IP must throw SsrfBlockedException", redirectBlocked)
        } finally {
            server.close()
            serverThread.join(1000)
        }
    }

    @Test
    fun `E5 coordinator commits generating first, writes ready asset on match, discards stale requestId, and preserves image on error`() = runBlocking {
        val (_, repo) = newRepo()
        val board = repo.createBoard("Media Board", BoardKind.PERSISTENT)
        val convId = "conv-media"
        val path = listOf("msg-1")
        val openaiProvider = MediaGenerationProviderSetting.OpenAI(
            name = "MediaOpenAI",
            apiKey = "sk-test",
            models = listOf(MediaGenerationModel(modelId = "gpt-image-1", kind = MediaKind.IMAGE)),
        )
        val testSettings = Settings(mediaGenerationProviders = listOf(openaiProvider))

        val coordScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val reqCounter = AtomicInteger(0)
            var currentBehavior: suspend (String) -> Flow<MediaGenerationTask> = {
                flowOf(
                    MediaGenerationTask(
                        id = "task-1",
                        provider = "openai",
                        status = MediaGenerationStatus.SUCCEEDED,
                        outputs = listOf(MediaGenerationOutput(data = samplePngBytes(), mimeType = "image/png")),
                    )
                )
            }

            val coordinator = BoardMediaGenCoordinator(
                repository = repo,
                scope = coordScope,
                loadSettings = { testSettings },
                generateWithMediaGen = { _, _, req ->
                    flow {
                        currentBehavior(req.prompt.orEmpty()).collect { emit(it) }
                    }
                },
                generateWithAi = { _, _ -> flowOf() },
                downloadBytes = { _, _, _ -> samplePngBytes() },
                normalizeImage = { raw, _ ->
                    NormalizedAsset(
                        fileName = buildGeneratedAssetFileName(raw, "png"),
                        bytes = raw,
                        mimeType = "image/png",
                        width = 1,
                        height = 1,
                    )
                },
                requestIdGenerator = { "req-${reqCounter.incrementAndGet()}" },
            )

            // --- Scenario A: Happy path (commits generating BEFORE remote generator finishes, then writes ready + asset) ---
            val gateA = CompletableDeferred<Unit>()
            var statusSeenDuringGen: String? = null
            var requestIdSeenDuringGen: String? = null
            currentBehavior = {
                flow {
                    val midRev = repo.resolve(board.id, convId, path)
                    val slotObj = midRev?.toSnapshot()?.state?.get("mediaSlots")?.jsonObject?.get("hero_scene")?.jsonObject
                    statusSeenDuringGen = slotObj?.get("status")?.jsonPrimitive?.contentOrNull
                    requestIdSeenDuringGen = slotObj?.get("requestId")?.jsonPrimitive?.contentOrNull
                    gateA.complete(Unit)
                    emit(
                        MediaGenerationTask(
                            id = "t-ok",
                            provider = "openai",
                            status = MediaGenerationStatus.SUCCEEDED,
                            outputs = listOf(MediaGenerationOutput(data = samplePngBytes(), mimeType = "image/png")),
                        )
                    )
                }
            }

            val resA = coordinator.enqueue(
                boardId = board.id,
                conversationId = convId,
                pathMessageIds = path,
                anchorMessageId = "msg-1",
                request = BoardMediaGenRequest(slotId = "hero_scene", prompt = "Sunset over harbor"),
            )
            assertTrue(resA is BoardMediaGenEnqueueResult.Started)
            val startedA = resA as BoardMediaGenEnqueueResult.Started
            gateA.await()
            assertEquals("Step 1 must commit status=generating before remote call completes", "generating", statusSeenDuringGen)
            assertEquals("req-1", requestIdSeenDuringGen)

            coordinator.activeJobFor(startedA.dedupeKey)?.join()
            val afterA = repo.resolve(board.id, convId, path)!!.toSnapshot()
            val slotA = afterA.state["mediaSlots"]!!.jsonObject["hero_scene"]!!.jsonObject
            assertEquals("ready", slotA["status"]?.jsonPrimitive?.contentOrNull)
            val generatedAssetRef = slotA["src"]?.jsonPrimitive?.contentOrNull.orEmpty()
            assertTrue("Expected asset:gen-<hash16>.png, got: $generatedAssetRef", generatedAssetRef.matches(Regex("^asset:gen-[0-9a-f]{16}\\.png$")))
            val fileNameA = generatedAssetRef.removePrefix("asset:")
            assertNotNull("Generated asset file must be persisted", repo.assetFile(board.id, fileNameA))

            // --- Scenario B: Stale requestId superseded mid-flight -> stale result discarded ---
            val startedBGate = CompletableDeferred<Unit>()
            val resumeBGate = CompletableDeferred<Unit>()
            val alternateBytes = samplePngBytes() + byteArrayOf(0x00)
            currentBehavior = {
                flow {
                    startedBGate.complete(Unit)
                    resumeBGate.await()
                    emit(
                        MediaGenerationTask(
                            id = "t-stale",
                            provider = "openai",
                            status = MediaGenerationStatus.SUCCEEDED,
                            outputs = listOf(MediaGenerationOutput(data = alternateBytes, mimeType = "image/png")),
                        )
                    )
                }
            }
            val resB = coordinator.enqueue(
                boardId = board.id,
                conversationId = convId,
                pathMessageIds = path,
                anchorMessageId = "msg-1",
                request = BoardMediaGenRequest(slotId = "hero_scene", prompt = "Stormy sea"),
            ) as BoardMediaGenEnqueueResult.Started
            startedBGate.await()

            // Supersede requestId on the branch while generation is still in flight
            repo.commitOnBranch(board.id, convId, path, "msg-1", BoardRevisionSource.USER) { _, _, _ ->
                listOf(
                    BoardOp.StateMerge(
                        buildJsonObject {
                            putJsonObject("mediaSlots") {
                                putJsonObject("hero_scene") {
                                    put("requestId", "req-superseded")
                                    put("status", "idle")
                                }
                            }
                        }
                    )
                )
            }
            resumeBGate.complete(Unit)
            coordinator.activeJobFor(resB.dedupeKey)?.join()

            val afterB = repo.resolve(board.id, convId, path)!!.toSnapshot()
            val slotB = afterB.state["mediaSlots"]!!.jsonObject["hero_scene"]!!.jsonObject
            assertEquals("Stale result must NOT overwrite superseded image", generatedAssetRef, slotB["src"]?.jsonPrimitive?.contentOrNull)
            assertEquals("idle", slotB["status"]?.jsonPrimitive?.contentOrNull)
            assertEquals("req-superseded", slotB["requestId"]?.jsonPrimitive?.contentOrNull)

            // --- Scenario C: Generation failure writes status="error" WITHOUT erasing existing image ---
            currentBehavior = {
                flow {
                    emit(
                        MediaGenerationTask(
                            id = "t-fail",
                            provider = "openai",
                            status = MediaGenerationStatus.FAILED,
                            error = me.rerere.mediagen.model.MediaGenerationError(code = "500", message = "Upstream rate limit"),
                        )
                    )
                }
            }
            val resC = coordinator.enqueue(
                boardId = board.id,
                conversationId = convId,
                pathMessageIds = path,
                anchorMessageId = "msg-1",
                request = BoardMediaGenRequest(slotId = "hero_scene", prompt = "Fail case"),
            ) as BoardMediaGenEnqueueResult.Started
            coordinator.activeJobFor(resC.dedupeKey)?.join()

            val afterC = repo.resolve(board.id, convId, path)!!.toSnapshot()
            val slotC = afterC.state["mediaSlots"]!!.jsonObject["hero_scene"]!!.jsonObject
            assertEquals("error", slotC["status"]?.jsonPrimitive?.contentOrNull)
            assertTrue(slotC["error"]?.jsonPrimitive?.contentOrNull.orEmpty().contains("Upstream rate limit"))
            assertEquals("Failure must NOT erase existing image", generatedAssetRef, slotC["src"]?.jsonPrimitive?.contentOrNull)
        } finally {
            coordScope.cancel()
        }
    }

    // =========================================================================
    // E6: BoardOfflineHtmlExporter
    // =========================================================================

    @Test
    fun `E6 parseBoardHtmlAssetOrder parses real board_html into exact 8 CSS and 11 JS assets`() {
        val boardHtml = File(assetsRoot(), "board/board.html").readText()
        val (css, js) = BoardOfflineHtmlExporter.parseBoardHtmlAssetOrder(boardHtml)

        assertEquals(
            listOf(
                "board.css",
                "modules/artifact.css",
                "modules/clock.css",
                "modules/graph.css",
                "modules/messenger.css",
                "modules/corkboard.css",
                "modules/tabletop.css",
                "modules/ambient.css",
            ),
            css,
        )
        assertEquals(
            listOf(
                "board-icons.js",
                "board.js",
                "board-map.js",
                "board-map-editor.js",
                "modules/artifact.js",
                "modules/clock.js",
                "modules/graph.js",
                "modules/messenger.js",
                "modules/corkboard.js",
                "modules/tabletop.js",
                "modules/ambient.js",
            ),
            js,
        )
    }

    @Test
    fun `E6 sanitizePayloadForOfflineExport, escapeJsonForInlineScript, and buildHtml enforce offline CSP and XSS safety`() {
        val rawPayload = buildJsonObject {
            put("token", "secret-host-token")
            put("mode", "focus")
            put("boardId", "b-1")
            put("paused", false)
            put("ambientEnabled", true)
            putJsonArray("panels") {
                add(buildJsonObject {
                    put("id", "card_1")
                    put("title", "Status")
                    put("type", "COMPONENT")
                    put("content", """{"type":"text","text":"</script><img onerror=alert(1)>"}""")
                })
                add(buildJsonObject {
                    put("id", "gm_free")
                    put("title", "GM Secret Widget")
                    put("type", "FREE")
                    put("content", "<div>TOP_SECRET_GM_HTML</div><script>alert(1)</script>")
                })
            }
            putJsonObject("state") {
                put("note", "close </script> and <!-- comment \u2028\u2029")
            }
        }

        val inlineAssets = mapOf("hero.png" to samplePngDataUri())

        // 1. Player view (!revealHidden) omits raw FREE HTML and strips token
        val playerSanitized = BoardOfflineHtmlExporter.sanitizePayloadForOfflineExport(
            payload = rawPayload,
            revealHidden = false,
            inlineAssets = inlineAssets,
        )
        assertNull("Host token must be stripped", playerSanitized.payload["token"])
        assertEquals(true, playerSanitized.payload["offline"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(true, playerSanitized.payload["paused"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(false, playerSanitized.payload["ambientEnabled"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(listOf("GM Secret Widget"), playerSanitized.omittedFreePanelTitles)
        val playerPanels = playerSanitized.payload["panels"]!!.jsonArray
        val replacedFree = playerPanels[1].jsonObject
        assertEquals("COMPONENT", replacedFree["type"]?.jsonPrimitive?.contentOrNull)
        assertFalse(replacedFree["content"]!!.jsonPrimitive.content.contains("TOP_SECRET_GM_HTML"))

        // 2. GM view (revealHidden = true) retains raw FREE HTML
        val gmSanitized = BoardOfflineHtmlExporter.sanitizePayloadForOfflineExport(
            payload = rawPayload,
            revealHidden = true,
            inlineAssets = inlineAssets,
        )
        assertTrue(gmSanitized.omittedFreePanelTitles.isEmpty())
        val gmFree = gmSanitized.payload["panels"]!!.jsonArray[1].jsonObject
        assertEquals("FREE", gmFree["type"]?.jsonPrimitive?.contentOrNull)
        assertTrue(gmFree["content"]!!.jsonPrimitive.content.contains("TOP_SECRET_GM_HTML"))

        // 3. escapeJsonForInlineScript neutralizes </script>, <!--, U+2028, U+2029
        val escaped = BoardOfflineHtmlExporter.escapeJsonForInlineScript("""{"x":"</script><!--\u2028\u2029"}""")
        assertFalse(escaped.contains("</script>"))
        assertTrue(escaped.contains("\\u003c/script\\u003e"))
        assertTrue(escaped.contains("\\u003c!--"))
        assertTrue(escaped.contains("\\u2028"))
        assertTrue(escaped.contains("\\u2029"))

        // 4. buildHtml produces standalone offline HTML with strict CSP, escaped <title>, verbatim APK JS, and escaped payload
        val trustedJs = """var tag = "</div>"; if (a < b && c > d) { /* keep </ verbatim in trusted APK JS */ }"""
        val html = BoardOfflineHtmlExporter.buildHtml(
            title = """My <Board> & "Log" '1'""",
            sanitizedPayload = playerSanitized.payload,
            cssFiles = listOf("board.css" to "body{margin:0}"),
            jsFiles = listOf("board.js" to trustedJs),
            iconPacksJson = """{"core-map-v1":{"id":"core-map-v1","icons":{}}}""",
            exportedAtIso = "2026-12-11T00:00:00Z",
        )

        assertTrue(html.startsWith("<!DOCTYPE html>"))
        assertTrue("Offline CSP must block all network origins", html.contains(BoardOfflineHtmlExporter.OFFLINE_CSP))
        assertTrue("Offline CSP must contain default-src 'none'", html.contains("default-src 'none'"))
        assertFalse("Offline HTML must not allow rikkihub.local", html.contains("rikkihub.local"))
        assertTrue(
            "Title must be HTML-escaped",
            html.contains("<title>My &lt;Board&gt; &amp; &quot;Log&quot; &#39;1&#39;</title>"),
        )
        assertTrue("Trusted APK JS must be embedded verbatim without regex-munging </", html.contains(trustedJs))
        assertTrue("Payload </script> must be escaped as \\u003c/script\\u003e", html.contains("\\u003c/script\\u003e"))
        assertFalse("Host token must never appear in exported HTML", html.contains("secret-host-token"))
        assertFalse("Player-omitted FREE HTML must not leak into exported HTML", html.contains("TOP_SECRET_GM_HTML"))
        assertTrue(html.contains("<style data-asset=\"board.css\">"))
        assertTrue(html.contains("<script data-asset=\"board.js\">"))
        assertTrue(html.contains("rkBoardIcons.loadPacks(ICON_PACKS)"))
        assertTrue(html.contains("rkBoard.render(PAYLOAD)"))
    }

    @Test
    fun `E6 player-view fog projection strips fog-only entities, dangling relations, and unrevealed free-zone labels`() {
        val worldContent = """
            {
              "type":"map","version":2,"iconPack":"core-map-v1",
              "layers":[{
                "id":"main","label":"主场地","cols":20,"rows":14,
                "worldBounds":{"width":480,"height":336},
                "grid":{"type":"free","cellSize":24,"visible":true},
                "vectors":[
                  {"id":"v_west_area","kind":"polygon","points":[[42,40],[194,50],[182,152],[36,138]],"label":"西区建筑"},
                  {"id":"v_east_area","kind":"polygon","points":[[294,44],[442,62],[430,166],[284,146]],"label":"东区绿地"}
                ],
                "zones":[
                  {"id":"z_north","label":"北岸","polygon":[[16,16],[464,16],[464,186],[272,208],[132,162],[16,184]]},
                  {"id":"z_south","label":"南岸","polygon":[[16,234],[138,212],[280,278],[464,246],[464,320],[16,320]]}
                ],
                "fog":{"enabled":true,"defaultHidden":true,"shapes":[{"op":"reveal","kind":"circle","center":[135,110],"radius":130}]}
              }]
            }
        """.trimIndent()
        val interiorContent = """
            {
              "type":"map","version":2,"iconPack":"core-map-v1",
              "layers":[{
                "id":"1F","label":"一层","cols":12,"rows":8,
                "grid":{"type":"square","cellSize":32,"visible":true},
                "zones":[
                  {"id":"z_west_hall","label":"西厅前室","from":[0,0],"to":[5,4]},
                  {"id":"z_east_room","label":"东侧密室","from":[6,0],"to":[11,4]}
                ],
                "fog":{"enabled":true,"defaultHidden":true,"revealedRects":[{"from":[0,0],"to":[5,5]}]}
              }]
            }
        """.trimIndent()

        val state = JsonInstant.parseToJsonElement(
            """
            {
              "_entities":{
                "actor:lin":{"id":"actor:lin","kind":"actor","name":"林深","summary":"正勘察河畔场地。"},
                "actor:su":{"id":"actor:su","kind":"actor","name":"苏婉","summary":"在北岸外围待命。"},
                "actor:enemy":{"id":"actor:enemy","kind":"actor","name":"潜伏者","summary":"潜伏在南岸雾中。","hidden":"秘密计划"},
                "loc:hall":{"id":"loc:hall","kind":"location","name":"西厅入口","summary":"入口"},
                "item:key":{"id":"item:key","kind":"item","name":"密室钥匙","summary":"藏在西厅东侧房间内的铜钥匙。"}
              },
              "_relations":[
                {"from":"actor:lin","to":"actor:su","label":"搭档"},
                {"from":"actor:lin","to":"actor:enemy","label":"敌对伏击"}
              ],
              "_map_units":{
                "map_world":{
                  "layer":"main","current":"lin",
                  "markers":[
                    {"id":"lin","entityId":"actor:lin","layer":"main","x":146,"y":118,"label":"林深"},
                    {"id":"hall_pin","entityId":"loc:hall","layer":"main","x":82,"y":84,"label":"西厅入口"},
                    {"id":"ambush","entityId":"actor:enemy","layer":"main","x":370,"y":275,"label":"潜伏者"}
                  ]
                },
                "map_interior":{
                  "layer":"1F","current":"lin_in",
                  "markers":[
                    {"id":"lin_in","entityId":"actor:lin","layer":"1F","col":2,"row":2,"label":"林深"},
                    {"id":"secret_key","entityId":"item:key","layer":"1F","col":9,"row":2,"label":"密室钥匙"}
                  ]
                }
              }
            }
            """.trimIndent()
        ).jsonObject

        val edit = BoardSnapshot().apply(
            listOf(
                BoardOp.PanelAdd("map_world", "河畔场地", BoardPanelType.COMPONENT, worldContent, dock = null, index = null, pinned = false, collapsed = false, background = false, bare = false),
                BoardOp.PanelAdd("map_interior", "西厅内部", BoardPanelType.COMPONENT, interiorContent, dock = null, index = null, pinned = false, collapsed = false, background = false, bare = false),
                BoardOp.StateMerge(state),
            )
        ) { error("missing blob") }

        val filtered = BoardStateFilter.filterForViewer(edit.snapshot.state, revealHidden = false, emitRedactedFlags = true)
        val viewerState = BoardMap.fogFilterState(edit.snapshot, edit.newBlobs, filtered.state, revealHidden = false, filtered.omittedEntityIds)
        val fogOnlyEntities = BoardMap.collectFogOnlyHiddenEntityIds(edit.snapshot, edit.newBlobs, edit.snapshot.state, revealHidden = false, filtered.omittedEntityIds)
        assertEquals(setOf("actor:enemy", "item:key"), fogOnlyEntities)
        val projectedWorld = BoardMap.projectMapForViewer(worldContent, revealHidden = false)
        val projectedInterior = BoardMap.projectMapForViewer(interiorContent, revealHidden = false)

        val playerPayload = buildJsonObject {
            put("mode", "focus")
            put("state", viewerState)
            putJsonArray("panels") {
                add(buildJsonObject { put("id", "map_world"); put("type", "COMPONENT"); put("content", projectedWorld) })
                add(buildJsonObject { put("id", "map_interior"); put("type", "COMPONENT"); put("content", projectedInterior) })
            }
        }
        val sanitized = BoardOfflineHtmlExporter.sanitizePayloadForOfflineExport(
            payload = playerPayload,
            revealHidden = false,
            inlineAssets = emptyMap(),
            omitEntityIds = fogOnlyEntities,
        )
        val html = BoardOfflineHtmlExporter.buildHtml(
            title = "Fogged Board",
            sanitizedPayload = sanitized.payload,
            cssFiles = listOf("board.css" to ""),
            jsFiles = listOf("board.js" to ""),
            iconPacksJson = "{}",
            exportedAtIso = "2026-12-11T04:00:00Z",
        )

        val forbidden = listOf("ambush", "潜伏者", "secret_key", "密室钥匙", "秘密计划", "东侧密室", "东区绿地", "南岸", "敌对伏击")
        for (secret in forbidden) {
            assertFalse("Player-view offline HTML must NOT leak \"$secret\"", html.contains(secret))
        }
        // Visible entities (including off-map actor:su), visible zones, and visible relations must be preserved
        assertTrue("Visible actor:lin kept", html.contains("林深"))
        assertTrue("Off-map actor:su kept", html.contains("苏婉"))
        assertTrue("Visible relation kept", html.contains("搭档"))
        assertTrue("Visible zone 北岸 kept", html.contains("北岸"))
        assertTrue("Visible zone 西厅前室 kept", html.contains("西厅前室"))

        // GM view keeps everything
        val gmWorld = BoardMap.projectMapForViewer(worldContent, revealHidden = true)
        assertTrue(gmWorld.contains("南岸"))
        val gmState = BoardMap.fogFilterState(edit.snapshot, edit.newBlobs, edit.snapshot.state, revealHidden = true)
        assertTrue(gmState["_entities"]!!.jsonObject.containsKey("actor:enemy"))
        assertTrue(gmState["_entities"]!!.jsonObject.containsKey("item:key"))
    }
}
