package me.rerere.rikkihub.web.routes

import android.content.Context
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.rikkihub.data.board.BoardBackgroundMode
import me.rerere.rikkihub.data.board.BoardDiceBridge
import me.rerere.rikkihub.data.board.BoardDockLayout
import me.rerere.rikkihub.data.board.BoardMediaGenCoordinator
import me.rerere.rikkihub.data.board.BoardMediaGenEnqueueResult
import me.rerere.rikkihub.data.board.BoardMediaGenRequest
import me.rerere.rikkihub.data.board.BoardMode
import me.rerere.rikkihub.data.board.BoardOfflineHtmlExporter
import me.rerere.rikkihub.data.board.BoardOp
import me.rerere.rikkihub.data.board.BoardOpException
import me.rerere.rikkihub.data.board.BoardPanelType
import me.rerere.rikkihub.data.board.BoardPresetRegistry
import me.rerere.rikkihub.data.board.BoardRevisionSource
import me.rerere.rikkihub.data.board.BoardSkinModes
import me.rerere.rikkihub.data.board.BoardSkinResolver
import me.rerere.rikkihub.data.board.BoardSkinSpec
import me.rerere.rikkihub.data.board.CompanionEngine
import me.rerere.rikkihub.data.board.StewardFeed
import me.rerere.rikkihub.data.board.boardContentHash
import me.rerere.rikkihub.data.board.boardPayload
import me.rerere.rikkihub.data.board.collectBodyMapLayersByPanel
import me.rerere.rikkihub.data.board.collectLiveReachableAssetNames
import me.rerere.rikkihub.data.board.compileAdvanceTurnOp
import me.rerere.rikkihub.data.board.compilePatchItemOp
import me.rerere.rikkihub.data.board.resolveEntityMapActions
import me.rerere.rikkihub.data.board.validatePlayerStatePatch
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.resolveCollaboration
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.decodeSettings
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.CodedApiException
import me.rerere.rikkihub.web.NotFoundException
import kotlin.uuid.Uuid

internal const val WEB_BOARD_RUNTIME_CSP =
    "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; " +
        "img-src 'self' data: blob: http: https:; media-src 'self' data: blob: http: https:; font-src data: http: https:; " +
        "frame-src 'self' about: data:; frame-ancestors 'self'"

internal const val WEB_BOARD_ASSET_CSP =
    "default-src 'none'; style-src 'unsafe-inline'; sandbox"

internal const val MAX_BOARD_ACTION_BYTES = 160 * 1024
internal const val MAX_BOARD_ACTION_DEPTH = 32
private const val BOARD_STALE_GRACE_MS = 2_000L
private const val BOARD_MAP_EDITOR_JS = "board-map-editor.js"
private const val BOARD_WEB_BRIDGE_JS = "web-bridge.js"

private val ALLOWED_BOARD_ASSET_MIME = mapOf(
    "png" to ContentType.Image.PNG,
    "jpg" to ContentType.Image.JPEG,
    "jpeg" to ContentType.Image.JPEG,
    "webp" to ContentType("image", "webp"),
    "gif" to ContentType.Image.GIF,
    "svg" to ContentType.Image.SVG,
)

internal fun boardAssetContentType(name: String): ContentType? {
    val ext = name.substringAfterLast('.', "").lowercase()
    return ALLOWED_BOARD_ASSET_MIME[ext]
}

internal fun boardRuntimeAllowedPaths(
    boardHtml: String,
    includeMapEditor: Boolean = false,
): Set<String> {
    val (cssPaths, jsPaths) = BoardOfflineHtmlExporter.parseBoardHtmlAssetOrder(boardHtml)
    val filteredJs = if (includeMapEditor) jsPaths else jsPaths.filter { it != BOARD_MAP_EDITOR_JS }
    return LinkedHashSet<String>().apply {
        addAll(cssPaths)
        add(BOARD_WEB_BRIDGE_JS)
        addAll(filteredJs)
    }
}

internal fun buildWebBoardRuntimeHtml(
    boardHtml: String,
    includeMapEditor: Boolean = false,
): String {
    val (cssPaths, jsPaths) = BoardOfflineHtmlExporter.parseBoardHtmlAssetOrder(boardHtml)
    val filteredJs = if (includeMapEditor) jsPaths else jsPaths.filter { it != BOARD_MAP_EDITOR_JS }
    return buildString(2048) {
        appendLine("<!DOCTYPE html>")
        appendLine("<html>")
        appendLine("<head>")
        appendLine("<meta charset=\"utf-8\">")
        appendLine("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1, maximum-scale=1\">")
        appendLine("<meta http-equiv=\"Content-Security-Policy\" content=\"$WEB_BOARD_RUNTIME_CSP\">")
        for (css in cssPaths) {
            appendLine("<link rel=\"stylesheet\" href=\"${BoardOfflineHtmlExporter.escapeHtmlText(css)}\">")
        }
        appendLine("<script src=\"$BOARD_WEB_BRIDGE_JS\"></script>")
        for (js in filteredJs) {
            appendLine("<script src=\"${BoardOfflineHtmlExporter.escapeHtmlText(js)}\"></script>")
        }
        appendLine("</head>")
        appendLine("<body></body>")
        appendLine("</html>")
    }
}

@Serializable
data class WebBoardIconsResponse(
    val revision: Int,
    val packs: JsonObject,
)

@Serializable
data class WebBoardEnvelope(
    val board: WebBoardSnapshotDto?,
)

@Serializable
data class WebBoardSettingsDto(
    val revealHidden: Boolean,
    val allowSend: Boolean,
    val dockEnabled: Boolean,
    val dockMaxLines: Int,
    val dockMaxHeightDp: Int,
    val dockStyle: String,
    val backgroundMode: BoardBackgroundMode,
    val backgroundOpacity: Float,
    val ambientEnabled: Boolean,
    val reportInteractions: Boolean,
)

@Serializable
data class WebBoardLayoutDto(
    val dockCollapsed: Boolean,
    val trayView: String?,
)

@Serializable
data class WebBoardStatusDto(
    val canMaintain: Boolean,
    val maintaining: Boolean,
    val stale: Boolean,
)

@Serializable
data class WebBoardSkinDto(
    val id: String,
    val inheritHostColors: Boolean,
    val shared: Map<String, String>,
    val modes: BoardSkinModes,
    val amoledStrongOverrides: Map<String, String>,
)

@Serializable
data class WebBoardMapTargetDto(
    val panelId: String?,
    val layerId: String,
)

@Serializable
data class WebBoardEntityMapActionsDto(
    val showLocate: Boolean,
    val childMapTarget: WebBoardMapTargetDto?,
    val childMapLayerId: String? = null,
    val childMapPanelExplicit: Boolean = false,
)

@Serializable
data class WebBoardSnapshotDto(
    val id: String,
    val name: String,
    val kind: String,
    val inherited: Boolean,
    val locked: Boolean,
    val revisionId: String?,
    val parentRevisionId: String?,
    val revisionSource: String?,
    val updatedAt: Long,
    val updatedElsewhere: Boolean,
    val pathFingerprint: String,
    val iconRevision: Int,
    val settings: WebBoardSettingsDto,
    val layout: WebBoardLayoutDto,
    val status: WebBoardStatusDto,
    val payload: JsonObject,
    val skin: WebBoardSkinDto?,
    val freeAssetNames: List<String>,
    val entityMapActions: Map<String, WebBoardEntityMapActionsDto>,
    val mapPanelLayers: Map<String, List<String>>,
)

@Serializable
data class WebBoardActionResponse(
    val status: String,
    val revisionId: String? = null,
    val message: String? = null,
    val requestId: String? = null,
)

@Serializable
private data class WebBoardPinPatch(
    val panelId: String,
    val pinned: Boolean,
)

@Serializable
private data class WebBoardCollapsePatch(
    val panelId: String,
    val collapsed: Boolean,
)

@Serializable
private data class WebBoardLocalEntry(
    val panelId: String,
    val key: String,
    val value: JsonElement? = null,
)

@Serializable
private data class WebBoardLayoutPatchRequest(
    val boardId: String,
    val pin: WebBoardPinPatch? = null,
    val collapse: WebBoardCollapsePatch? = null,
    val local: List<WebBoardLocalEntry>? = null,
    val dockCollapsed: Boolean? = null,
    val trayView: String? = null,
    val clearTrayView: Boolean = false,
)

@Serializable
private data class WebBoardSettingsPatchRequest(
    val boardId: String,
    val revealHidden: Boolean? = null,
)

@Serializable
private data class WebBoardDismissElsewhereRequest(
    val boardId: String,
)

private fun BoardSkinSpec.toWebDto() = WebBoardSkinDto(
    id = id,
    inheritHostColors = inheritHostColors,
    shared = shared,
    modes = modes,
    amoledStrongOverrides = amoledStrongOverrides,
)

internal fun sourceChangedConflict(): Nothing =
    throw CodedApiException(
        HttpStatusCode.Conflict,
        "BOARD_SOURCE_CHANGED",
        "Board state changed; refresh and retry",
    )

/**
 * Public read-only board runtime assets (same trust model as `/api/vendor/mermaid.min.js`).
 * Serves zero user data; strictly allowlisted from `assets/board/board.html` + `web-bridge.js`.
 */
fun Route.boardRuntimePublicRoutes(context: Context) {
    boardRuntimePublicRoutes { relativePath ->
        runCatching { context.assets.open("board/$relativePath").use { it.readBytes() } }.getOrNull()
    }
}

internal fun Route.boardRuntimePublicRoutes(readBoardAsset: (String) -> ByteArray?) {
    val cacheMutex = Mutex()
    val cachedBoardHtml = java.util.concurrent.atomic.AtomicReference<String?>(null)
    val cachedAllowedPaths = java.util.concurrent.atomic.AtomicReference<Set<String>?>(null)
    val cachedIndexHtml = java.util.concurrent.atomic.AtomicReference<String?>(null)
    val cachedEditorHtml = java.util.concurrent.atomic.AtomicReference<String?>(null)

    suspend fun loadBoardHtml(): String {
        cachedBoardHtml.get()?.let { return it }
        return cacheMutex.withLock {
            cachedBoardHtml.get()?.let { return@withLock it }
            val loaded = withContext(Dispatchers.IO) {
                readBoardAsset("board.html")?.toString(Charsets.UTF_8)
                    ?: error("Missing board/board.html asset")
            }
            cachedBoardHtml.set(loaded)
            loaded
        }
    }

    suspend fun loadAllowedPaths(): Set<String> {
        cachedAllowedPaths.get()?.let { return it }
        val html = loadBoardHtml()
        return cacheMutex.withLock {
            cachedAllowedPaths.get()?.let { return@withLock it }
            boardRuntimeAllowedPaths(html, includeMapEditor = true).also { cachedAllowedPaths.set(it) }
        }
    }

    suspend fun loadRuntimeHtml(includeMapEditor: Boolean): String {
        val holder = if (includeMapEditor) cachedEditorHtml else cachedIndexHtml
        holder.get()?.let { return it }
        val html = loadBoardHtml()
        return cacheMutex.withLock {
            holder.get()?.let { return@withLock it }
            buildWebBoardRuntimeHtml(html, includeMapEditor = includeMapEditor).also { holder.set(it) }
        }
    }

    route("/board/runtime") {
        // A separate opaque document keeps panel scripts out of the host document's script policy.
        get("/panel.html") {
            call.response.header("Content-Security-Policy",
                "sandbox allow-scripts; default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; " +
                    "img-src data: blob: http: https:; media-src data: blob: http: https:; font-src data: http: https:; frame-ancestors 'self'")
            call.respondText(
                """<!doctype html><meta charset="utf-8"><script>
                    if (parent !== window) {
                      addEventListener("message", function load(event) {
                        if (event.source !== parent || typeof event.data?.boardDocument !== "string") return;
                        removeEventListener("message", load);
                        document.open();
                        document.write(event.data.boardDocument);
                        document.close();
                      });
                      parent.postMessage({type:"boardDocumentReady"}, "*");
                    }
                </script>""", ContentType.Text.Html.withCharset(Charsets.UTF_8),
            )
        }
        for ((path, editor) in listOf("/index.html" to false, "/editor.html" to true)) {
            get(path) {
                val html = loadRuntimeHtml(includeMapEditor = editor)
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.response.header("Content-Security-Policy", WEB_BOARD_RUNTIME_CSP)
                call.respondText(
                    text = html,
                    contentType = ContentType.Text.Html.withCharset(Charsets.UTF_8),
                )
            }
        }

        get("/{path...}") {
            val relativePath = call.pathParameters.getAll("path")?.joinToString("/")
                ?: throw NotFoundException("Runtime asset not found")
            if (relativePath !in loadAllowedPaths()) {
                throw NotFoundException("Runtime asset not found")
            }
            val bytes = withContext(Dispatchers.IO) { readBoardAsset(relativePath) }
                ?: throw NotFoundException("Runtime asset not found")
            val contentType = when (relativePath.substringAfterLast('.', "").lowercase()) {
                "js" -> ContentType.Text.JavaScript.withCharset(Charsets.UTF_8)
                "css" -> ContentType.Text.CSS.withCharset(Charsets.UTF_8)
                else -> throw NotFoundException("Runtime asset not found")
            }
            call.response.header(HttpHeaders.CacheControl, "no-cache")
            call.respondBytes(bytes = bytes, contentType = contentType)
        }
    }
}

/**
 * Authenticated board data, asset, and interactive mutation routes.
 */
fun Route.boardRoutes(
    chat: ChatService,
    conversations: ConversationRepository,
    settingsStore: SettingsStore,
    presetRegistry: BoardPresetRegistry? = null,
    mediaGenCoordinator: BoardMediaGenCoordinator? = null,
    services: WebBoardServices? = null,
) {
    val access = WebBoardAccess(chat, conversations)
    if (services != null) {
        route("/board/library") {
            boardHomeRoutes(access, services, settingsStore, chat)
        }
    }
    route("/conversations/{id}/board") {
        if (services != null) {
            boardEditRoutes(access, services)
            boardManagementRoutes(access, services, settingsStore)
        }
        if (presetRegistry != null) boardMapRoutes(access, presetRegistry)
    }
    boardRoutes(
        boardRepository = chat.boardRepository,
        loadConversation = access::loadConversation,
        materializeConversation = { id, assistantId ->
            chat.materializeConversation(id, preferredAssistantId = assistantId)
        },
        isConversationGenerating = { id ->
            chat.getGenerationJobStateFlow(id).first() != null
        },
        findAssistant = { assistantId ->
            settingsStore.settingsFlow.value.getAssistantById(assistantId)
        },
        steward = chat.boardSteward,
        presetRegistry = presetRegistry,
        mediaGenCoordinator = mediaGenCoordinator,
    )
}

internal fun Route.boardRoutes(
    boardRepository: BoardRepository,
    loadConversation: suspend (Uuid) -> Conversation?,
    materializeConversation: suspend (Uuid, Uuid) -> Unit,
    isConversationGenerating: suspend (Uuid) -> Boolean = { false },
    findAssistant: (Uuid) -> Assistant? = { null },
    steward: CompanionEngine? = null,
    presetRegistry: BoardPresetRegistry? = null,
    mediaGenCoordinator: BoardMediaGenCoordinator? = null,
) {
    suspend fun requireConversation(id: Uuid): Conversation =
        loadConversation(id) ?: throw NotFoundException("Conversation not found")

    suspend fun requireBoardBinding(conversation: Conversation, expectedBoardId: String) {
        val currentId = boardRepository.effectiveBoardId(conversation.id.toString(), conversation.assistantId.toString())
        if (currentId == null || currentId != expectedBoardId) sourceChangedConflict()
    }

    get("/board/icons") {
        val catalog = presetRegistry?.ensureLoaded()
        val packsObj = catalog?.runtimeIconPacksJson?.let { raw ->
            runCatching { JsonInstant.parseToJsonElement(raw).jsonObject }.getOrNull()
        } ?: JsonObject(emptyMap())
        call.response.header(HttpHeaders.CacheControl, "private, no-cache")
        call.respond(
            WebBoardIconsResponse(
                revision = catalog?.revision ?: 0,
                packs = packsObj,
            )
        )
    }

    route("/conversations/{id}/board") {
        get {
            val id = call.parameters["id"].toUuid()
            val conversation = requireConversation(id)
            val messages = conversation.currentMessages
            val pathIds = messages.map { it.id.toString() }
            val view = boardRepository.getView(
                conversationId = id.toString(),
                assistantId = conversation.assistantId.toString(),
                pathMessageIds = pathIds,
            )
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            if (view == null) {
                return@get call.respond(WebBoardEnvelope(board = null))
            }

            val catalog = presetRegistry?.ensureLoaded()
            val skinId = BoardSkinResolver.skinIdOf(view.snapshot.theme)
            val skin = catalog?.resolveSkin(skinId)?.spec
            val recentDice = BoardDiceBridge.extractRecentRolls(messages)
            val activeMediaGen = mediaGenCoordinator?.activeRequestIds()
            val payload = boardPayload(
                view = view,
                mode = BoardMode.FOCUS,
                vars = emptyMap(),
                labels = emptyMap(),
                recentDice = recentDice,
                activeMediaGenRequestIds = activeMediaGen,
            )
            val viewerState = payload["state"] as? JsonObject ?: JsonObject(emptyMap())
            val entities = viewerState["_entities"] as? JsonObject
            val entityMapActions = if (entities.isNullOrEmpty()) {
                emptyMap()
            } else {
                buildMap {
                    for ((entityId, el) in entities) {
                        val entityObj = el as? JsonObject ?: continue
                        val actions = resolveEntityMapActions(
                            snapshot = view.snapshot,
                            blobs = view.blobs,
                            fogFilteredState = viewerState,
                            revealHidden = view.settings.revealHidden,
                            entityId = entityId,
                            entity = entityObj,
                            fromPanelId = null,
                        )
                        put(
                            entityId,
                            WebBoardEntityMapActionsDto(
                                showLocate = actions.showLocate,
                                childMapTarget = actions.childMapTarget?.let {
                                    WebBoardMapTargetDto(it.panelId, it.layerId)
                                },
                                childMapLayerId = actions.childMapLayerId,
                                childMapPanelExplicit = actions.childMapPanelExplicit,
                            ),
                        )
                    }
                }
            }
            val mapPanelLayers = collectBodyMapLayersByPanel(view.snapshot, view.blobs)
            val hasFreePanel = view.snapshot.panels.any { it.type == BoardPanelType.FREE }
            val freeAssetNames = if (!hasFreePanel) {
                emptyList()
            } else {
                collectLiveReachableAssetNames(
                    snapshot = view.snapshot,
                    blobs = view.blobs,
                    revealHidden = view.settings.revealHidden,
                ).filter { boardAssetContentType(it) != null }
            }

            val convKey = id.toString()
            val maintaining = steward != null && (
                convKey in steward.running.value || steward.activity.value[convKey] != null
                )
            val generating = isConversationGenerating(id)
            val stale = if (steward == null || view.board.locked || maintaining || generating) {
                false
            } else {
                val lastAssistantIdx = messages.indexOfLast { it.role == MessageRole.ASSISTANT }
                if (lastAssistantIdx < 0) {
                    false
                } else {
                    val replyPath = messages.subList(0, lastAssistantIdx + 1)
                    val reply = replyPath.last()
                    val replyMs = reply.createdAt.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()
                    val pastGrace = (System.currentTimeMillis() - replyMs) >= BOARD_STALE_GRACE_MS
                    if (!pastGrace || !StewardFeed.hasVisibleTail(replyPath) || replyMs < view.board.createdAt) {
                        false
                    } else {
                        withContext(Dispatchers.IO) {
                            val assistant = findAssistant(conversation.assistantId)
                            val solo = assistant?.let {
                                conversation.resolveCollaboration(it, view.settings).mode == CollaborationMode.SOLO
                            } == true
                            if (solo) {
                                !steward.soloCovered(id, view.board.id, messages)
                            } else {
                                val stewardRow = steward.observeSteward(id).first()
                                !steward.isReplyUpToDate(stewardRow, view.board.id, replyPath)
                            }
                        }
                    }
                }
            }

            val dockStyle = BoardDockLayout.parseDockStyle(view.snapshot.theme).name.lowercase()
            call.respond(
                WebBoardEnvelope(
                    board = WebBoardSnapshotDto(
                        id = view.board.id,
                        name = view.board.name,
                        kind = view.board.kind,
                        inherited = view.inherited,
                        locked = view.board.locked,
                        revisionId = view.revision?.id,
                        parentRevisionId = view.revision?.parentRevisionId,
                        revisionSource = view.revision?.source,
                        updatedAt = view.board.updatedAt,
                        updatedElsewhere = view.updatedElsewhere,
                        pathFingerprint = boardContentHash(pathIds.joinToString(",")),
                        iconRevision = catalog?.revision ?: 0,
                        settings = WebBoardSettingsDto(
                            revealHidden = view.settings.revealHidden,
                            allowSend = view.settings.allowSend,
                            dockEnabled = view.settings.dockEnabled,
                            dockMaxLines = view.settings.dockMaxLines,
                            dockMaxHeightDp = view.settings.dockMaxHeightDp,
                            dockStyle = dockStyle,
                            backgroundMode = view.settings.backgroundMode,
                            backgroundOpacity = view.settings.backgroundOpacity,
                            ambientEnabled = view.settings.ambientEnabled,
                            reportInteractions = view.settings.reportInteractions,
                        ),
                        layout = WebBoardLayoutDto(
                            dockCollapsed = view.layout.dockCollapsed,
                            trayView = view.layout.trayView,
                        ),
                        status = WebBoardStatusDto(
                            canMaintain = true,
                            maintaining = maintaining,
                            stale = stale,
                        ),
                        payload = payload,
                        skin = skin?.toWebDto(),
                        freeAssetNames = freeAssetNames,
                        entityMapActions = entityMapActions,
                        mapPanelLayers = mapPanelLayers,
                    )
                )
            )
        }

        get("/assets/{name}") {
            val id = call.parameters["id"].toUuid()
            val name = call.parameters["name"]?.trim().orEmpty()
            if (!BoardRepository.isValidAssetName(name)) {
                throw NotFoundException("Asset not found")
            }
            val contentType = boardAssetContentType(name)
                ?: throw NotFoundException("Asset not found")
            val conversation = requireConversation(id)
            val pathIds = conversation.currentMessages.map { it.id.toString() }
            val view = boardRepository.getView(
                conversationId = id.toString(),
                assistantId = conversation.assistantId.toString(),
                pathMessageIds = pathIds,
            ) ?: throw NotFoundException("Asset not found")
            val queryBoardId = call.request.queryParameters["boardId"]?.trim()
            if (!queryBoardId.isNullOrEmpty() && queryBoardId != view.board.id) {
                throw NotFoundException("Asset not found")
            }
            if (!view.settings.revealHidden) {
                val reachable = collectLiveReachableAssetNames(
                    snapshot = view.snapshot,
                    blobs = view.blobs,
                    revealHidden = false,
                )
                if (name !in reachable) {
                    throw NotFoundException("Asset not found")
                }
            }
            val file = withContext(Dispatchers.IO) {
                val candidate = boardRepository.assetFile(view.board.id, name) ?: return@withContext null
                val rootCanon = boardRepository.assetDir(view.board.id).canonicalFile
                val fileCanon = candidate.canonicalFile
                if (fileCanon.parentFile != rootCanon || !fileCanon.isFile) return@withContext null
                fileCanon
            } ?: throw NotFoundException("Asset not found")

            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.response.header("Content-Security-Policy", WEB_BOARD_ASSET_CSP)
            call.respondOutputStream(contentType = contentType) {
                withContext(Dispatchers.IO) {
                    file.inputStream().use { input -> input.copyTo(this@respondOutputStream) }
                }
            }
        }

        post("/actions") {
            val id = call.parameters["id"].toUuid()
            val obj = call.receiveBoardRequest<JsonObject>()

            fun str(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            fun bool(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

            val type = str("type")?.trim().orEmpty()
            val boardId = str("boardId")?.trim().takeIf { !it.isNullOrEmpty() }
                ?: throw BadRequestException("Missing boardId")
            val expectedPathFp = str("pathFingerprint")?.trim().takeIf { !it.isNullOrEmpty() }
                ?: throw BadRequestException("Missing pathFingerprint")
            val expectedReveal = bool("revealHidden")
                ?: throw BadRequestException("Missing revealHidden")

            val conversation = requireConversation(id)
            val pathIds = conversation.currentMessages.map { it.id.toString() }
            val actualPathFp = boardContentHash(pathIds.joinToString(","))
            if (actualPathFp != expectedPathFp) sourceChangedConflict()

            suspend fun verifySourceBeforeCommit() {
                val latestConv = loadConversation(id) ?: sourceChangedConflict()
                val latestPathIds = latestConv.currentMessages.map { it.id.toString() }
                if (boardContentHash(latestPathIds.joinToString(",")) != expectedPathFp) sourceChangedConflict()
                val currentBoardId = boardRepository.effectiveBoardId(id.toString(), latestConv.assistantId.toString())
                if (currentBoardId != boardId) sourceChangedConflict()
                val currentReveal = boardRepository.getBoard(boardId)?.decodeSettings()?.revealHidden
                if (currentReveal != expectedReveal) sourceChangedConflict()
            }

            verifySourceBeforeCommit()
            materializeConversation(id, conversation.assistantId)
            val anchor = pathIds.lastOrNull()

            val response = try {
                when (type) {
                    "setState" -> {
                        val patch = obj["patch"] as? JsonObject
                            ?: throw BadRequestException("Missing state patch")
                        val revision = boardRepository.commitOnBranch(
                            boardId = boardId,
                            conversationId = id.toString(),
                            pathMessageIds = pathIds,
                            anchorMessageId = anchor,
                            source = BoardRevisionSource.USER,
                            beforeCommit = { verifySourceBeforeCommit() },
                        ) { _, latestSnapshot, latestBlobs ->
                            if (!expectedReveal) {
                                validatePlayerStatePatch(latestSnapshot, latestBlobs, patch)
                            }
                            listOf(BoardOp.StateMerge(patch))
                        }
                        WebBoardActionResponse(status = "ok", revisionId = revision.id)
                    }

                    "patchItem" -> {
                        val arrayPath = str("arrayPath")?.trim()?.takeIf { it.isNotEmpty() }
                            ?: throw BadRequestException("Missing arrayPath")
                        val rowId = str("rowId")?.trim()?.takeIf { it.isNotEmpty() }
                            ?: throw BadRequestException("Missing rowId")
                        val field = str("field")?.trim()?.takeIf { it.isNotEmpty() }
                            ?: throw BadRequestException("Missing field")
                        val value = obj["value"] ?: throw BadRequestException("Missing value")
                        val revision = boardRepository.tryCommitOnBranch(
                            boardId = boardId,
                            conversationId = id.toString(),
                            pathMessageIds = pathIds,
                            anchorMessageId = anchor,
                            source = BoardRevisionSource.USER,
                            beforeCommit = { verifySourceBeforeCommit() },
                        ) { _, latestSnapshot, _ ->
                            compilePatchItemOp(
                                state = latestSnapshot.state,
                                arrayPath = arrayPath,
                                rowId = rowId,
                                field = field,
                                value = value,
                                revealHidden = expectedReveal,
                            )?.let(::listOf)
                        }
                        WebBoardActionResponse(status = "ok", revisionId = revision?.id)
                    }

                    "advanceTurn" -> {
                        val entriesPath = str("entriesPath")?.trim()?.takeIf { it.isNotEmpty() }
                            ?: throw BadRequestException("Missing entriesPath")
                        val activePath = str("activePath")?.trim()?.takeIf { it.isNotEmpty() }
                            ?: throw BadRequestException("Missing activePath")
                        val roundPath = str("roundPath")?.trim()?.takeIf { it.isNotEmpty() }
                        val delta = ((obj["delta"] as? JsonPrimitive)?.intOrNull ?: 1).coerceIn(-1, 1)
                        if (delta == 0) throw BadRequestException("Invalid delta")
                        val revision = boardRepository.tryCommitOnBranch(
                            boardId = boardId,
                            conversationId = id.toString(),
                            pathMessageIds = pathIds,
                            anchorMessageId = anchor,
                            source = BoardRevisionSource.USER,
                            beforeCommit = { verifySourceBeforeCommit() },
                        ) { _, latestSnapshot, _ ->
                            compileAdvanceTurnOp(
                                state = latestSnapshot.state,
                                entriesPath = entriesPath,
                                activePath = activePath,
                                roundPath = roundPath,
                                delta = delta,
                                revealHidden = expectedReveal,
                            )?.let(::listOf)
                        }
                        WebBoardActionResponse(status = "ok", revisionId = revision?.id)
                    }

                    "requestMediaGen" -> {
                        val coordinator = mediaGenCoordinator
                            ?: return@post call.respond(
                                WebBoardActionResponse(
                                    status = "unavailable",
                                    message = "未启用看板生图服务",
                                )
                            )
                        coordinator.recoverStaleGeneratingSlots(
                            boardId = boardId,
                            conversationId = id.toString(),
                            pathMessageIds = pathIds,
                            anchorMessageId = anchor,
                        )
                        val req = BoardMediaGenRequest(
                            slotId = str("slotId").orEmpty(),
                            aspect = str("aspect").orEmpty().ifBlank { "16:9" },
                            prompt = str("prompt").orEmpty(),
                            styleHint = str("styleHint").orEmpty(),
                            targetStatePath = str("targetStatePath").orEmpty(),
                            entityId = str("entityId").orEmpty(),
                        )
                        val boardSettings = boardRepository.getBoard(boardId)?.decodeSettings()
                        when (
                            val res = coordinator.enqueue(
                                boardId = boardId,
                                conversationId = id.toString(),
                                pathMessageIds = pathIds,
                                anchorMessageId = anchor,
                                request = req,
                                boardSettings = boardSettings,
                            )
                        ) {
                            is BoardMediaGenEnqueueResult.Started -> WebBoardActionResponse(
                                status = "started",
                                requestId = res.requestId,
                            )
                            is BoardMediaGenEnqueueResult.AlreadyInFlight -> WebBoardActionResponse(
                                status = "already_in_flight",
                                message = "图片正在生成中，请稍候",
                            )
                            is BoardMediaGenEnqueueResult.NotConfigured -> WebBoardActionResponse(
                                status = "not_configured",
                                message = res.reason,
                            )
                            is BoardMediaGenEnqueueResult.ConfiguredModelMissing -> WebBoardActionResponse(
                                status = "model_missing",
                                message = res.reason,
                            )
                            is BoardMediaGenEnqueueResult.Rejected -> WebBoardActionResponse(
                                status = "rejected",
                                message = res.reason,
                            )
                        }
                    }

                    else -> throw BadRequestException("Unsupported board action")
                }
            } catch (e: BoardRepository.SourceChanged) {
                sourceChangedConflict()
            } catch (e: BoardOpException) {
                throw BadRequestException(e.message ?: "Invalid board operation")
            }

            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respond(response)
        }

        patch("/layout") {
            val id = call.parameters["id"].toUuid()
            val req = try {
                call.receiveBoardRequest<WebBoardLayoutPatchRequest>()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                throw BadRequestException("Invalid layout patch")
            }
            if (req.boardId.isBlank()) throw BadRequestException("Missing boardId")
            if (req.trayView != null && req.trayView !in setOf("tray", "all")) {
                throw BadRequestException("Invalid trayView")
            }
            val conversation = requireConversation(id)
            requireBoardBinding(conversation, req.boardId)
            materializeConversation(id, conversation.assistantId)

            boardRepository.updateLayout(req.boardId) { current ->
                var next = current
                req.pin?.let { p ->
                    if (p.panelId.isNotBlank()) {
                        next = next.copy(pinned = next.pinned + (p.panelId to p.pinned))
                    }
                }
                req.collapse?.let { c ->
                    if (c.panelId.isNotBlank()) {
                        next = next.copy(collapsed = next.collapsed + (c.panelId to c.collapsed))
                    }
                }
                req.local?.takeIf { it.isNotEmpty() }?.let { entries ->
                    val nextLocal = next.local.toMutableMap()
                    for (entry in entries) {
                        if (entry.panelId.isBlank() || entry.key.isBlank()) continue
                        val panelObj = (nextLocal[entry.panelId] ?: JsonObject(emptyMap())).toMutableMap()
                        val value = entry.value
                        if (value == null || value is JsonNull) {
                            panelObj.remove(entry.key)
                        } else {
                            panelObj[entry.key] = value
                        }
                        nextLocal[entry.panelId] = JsonObject(panelObj)
                    }
                    next = next.copy(local = nextLocal)
                }
                req.dockCollapsed?.let { collapsed ->
                    next = next.copy(dockCollapsed = collapsed)
                }
                if (req.clearTrayView) {
                    next = next.copy(trayView = null)
                } else if (req.trayView != null) {
                    next = next.copy(trayView = req.trayView)
                }
                next
            }
            call.respond(mapOf("status" to "ok"))
        }

        patch("/settings") {
            val id = call.parameters["id"].toUuid()
            val req = try {
                call.receiveBoardRequest<WebBoardSettingsPatchRequest>()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                throw BadRequestException("Invalid board settings patch")
            }
            if (req.boardId.isBlank()) throw BadRequestException("Missing boardId")
            val conversation = requireConversation(id)
            requireBoardBinding(conversation, req.boardId)
            materializeConversation(id, conversation.assistantId)

            if (req.revealHidden != null) {
                boardRepository.updateSettings(req.boardId) { current ->
                    current.copy(revealHidden = req.revealHidden)
                }
            }
            call.respond(mapOf("status" to "ok"))
        }

        post("/dismiss-elsewhere") {
            val id = call.parameters["id"].toUuid()
            val req = try {
                call.receiveBoardRequest<WebBoardDismissElsewhereRequest>()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                throw BadRequestException("Invalid request")
            }
            if (req.boardId.isBlank()) throw BadRequestException("Missing boardId")
            val conversation = requireConversation(id)
            requireBoardBinding(conversation, req.boardId)
            materializeConversation(id, conversation.assistantId)
            boardRepository.dismissElsewhere(req.boardId, id.toString())
            call.respond(mapOf("status" to "ok"))
        }
    }
}
