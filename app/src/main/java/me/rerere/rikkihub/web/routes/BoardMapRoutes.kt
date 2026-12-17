package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpHeaders
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkihub.data.board.BoardLimits
import me.rerere.rikkihub.data.board.BoardMap
import me.rerere.rikkihub.data.board.BoardOpException
import me.rerere.rikkihub.data.board.BoardPackCodec
import me.rerere.rikkihub.data.board.BoardPackException
import me.rerere.rikkihub.data.board.BoardPanelType
import me.rerere.rikkihub.data.board.BoardPresetRegistry
import me.rerere.rikkihub.data.repository.toSnapshot
import me.rerere.rikkihub.ui.pages.chat.board.BoardMessage
import me.rerere.rikkihub.ui.pages.chat.board.compileAndCommitMapEditSave
import me.rerere.rikkihub.ui.pages.chat.board.safeExportFileName
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.BadRequestException

@Serializable
private data class MapEditorRequest(
    val source: WebBoardStamp,
    val event: JsonObject,
    val confirmedRevisionId: String? = null,
)

@Serializable
private data class MapSaveReply(
    val editorSessionId: String,
    val requestId: String,
    val status: String,
    val message: String,
    val createdIds: Map<String, String>,
)

@Serializable
private data class MapExportReply(val fileName: String, val json: String)

internal fun Route.boardMapRoutes(access: WebBoardAccess, registry: BoardPresetRegistry) {
    val repository = access.repository
    post("/map") {
        val id = call.parameters["id"].toUuid()
        val body = call.receiveBoardRequest<MapEditorRequest>(MAX_BOARD_ACTION_BYTES + 1024)
        val source = access.checked(id, body.source)
        val view = source.requireBoard()
        if (!view.settings.revealHidden || view.revision == null) sourceChangedConflict()
        val boardId = view.board.id
        call.response.header(HttpHeaders.CacheControl, "private, no-store")
        when (val event = BoardMessage.parse(body.event.toString())) {
            is BoardMessage.MapEditSave -> {
                val request = event.request
                if (request.boardId != boardId || request.baseRevisionId == null) sourceChangedConflict()
                if (request.forceOverwrite && body.confirmedRevisionId != view.revision.id) sourceChangedConflict()

                // The draft retains its opening revision. The source stamp pins the version the
                // client most recently saw, so a second write cannot replay a completed save.
                val base = repository.getRevision(request.baseRevisionId)
                    ?.takeIf { it.boardId == boardId }?.toSnapshot() ?: sourceChangedConflict()
                val blobs = repository.loadBlobs(boardId, base.panels)
                val panel = base.panels.firstOrNull { it.id == request.panelId } ?: sourceChangedConflict()
                val map = BoardMap.walkPanelV2Maps(panel, blobs::get).firstOrNull { it.nodePath == request.nodePath }
                if (map == null || map.node["editable"] == JsonPrimitive(false)) sourceChangedConflict()

                access.materialize(source)
                val result = try {
                    compileAndCommitMapEditSave(
                        repository = repository,
                        boardId = boardId,
                        conversationId = id.toString(),
                        pathMessageIds = source.path,
                        anchorMessageId = source.path.lastOrNull(),
                        baseSnapshot = base,
                        baseBlobs = blobs,
                        availableAssets = withContext(Dispatchers.IO) {
                            repository.listAssets(boardId).mapTo(hashSetOf()) { it.name }
                        },
                        availableIcons = registry.ensureLoaded().availableIconIds,
                        request = request,
                        beforeCommit = { access.checked(id, body.source) },
                    )
                } catch (e: BoardOpException) {
                    throw BadRequestException(e.message ?: "Invalid map edit")
                }
                call.respond(
                    MapSaveReply(event.editorSessionId, result.requestId, result.status, result.message, result.createdIds)
                )
            }
            is BoardMessage.ExportMap -> {
                val panel = view.snapshot.panels.firstOrNull { it.id == event.panelId } ?: sourceChangedConflict()
                if (BoardMap.walkPanelV2Maps(panel, view.blobs::get).isEmpty()) sourceChangedConflict()
                val title = event.title.trim().ifBlank { event.panelId }
                val json = try {
                    BoardPackCodec.checkRawLimits(event.content, BoardLimits.PANEL_BYTES, BoardPackCodec.MAX_PACK_DEPTH)
                    val node = JsonInstant.parseToJsonElement(event.content) as? JsonObject
                    if (node == null || !BoardMap.isV2(node) || BoardMap.layers(node).isEmpty()) {
                        throw BadRequestException("Expected a map with at least one layer")
                    }
                    BoardPackCodec.exportPanel(
                        panelId = event.panelId,
                        title = title,
                        type = BoardPanelType.COMPONENT,
                        content = event.content,
                        dock = null,
                        pinned = false,
                        collapsed = false,
                        background = false,
                        bare = false,
                        dockOnly = false,
                        tray = false,
                    ).also { BoardPackCodec(registry).inspect(it) }
                } catch (e: BoardPackException) {
                    throw BadRequestException(e.message ?: "Invalid map package")
                } catch (_: SerializationException) {
                    throw BadRequestException("Invalid map JSON")
                }
                access.checked(id, body.source)
                call.respond(MapExportReply(safeExportFileName(title), json))
            }
            else -> throw BadRequestException("Expected a map save or export")
        }
    }
}
