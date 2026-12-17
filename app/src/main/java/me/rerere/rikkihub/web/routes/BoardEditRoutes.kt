package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveStream
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import me.rerere.rikkihub.data.board.BoardLimits
import me.rerere.rikkihub.data.board.BoardSnapshotCaptureRequest
import me.rerere.rikkihub.data.board.BoardPanelType
import me.rerere.rikkihub.data.board.BoardThemeMode
import me.rerere.rikkihub.data.board.BoardOp
import me.rerere.rikkihub.data.board.BoardOpException
import me.rerere.rikkihub.data.board.BoardPackCodec
import me.rerere.rikkihub.data.board.BoardPackException
import me.rerere.rikkihub.data.board.BoardRevisionSource
import me.rerere.rikkihub.data.board.boardContentHash
import me.rerere.rikkihub.data.board.editableFields
import me.rerere.rikkihub.data.board.expandUserOpsWithOrphanCleanup
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.BoardView
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.toSnapshot
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.JsonInstantPretty
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.NotFoundException
import kotlin.uuid.Uuid

@Serializable
internal data class WebBoardStamp(
    val boardId: String?,
    val revisionId: String?,
    val pathFingerprint: String,
    val revealHidden: Boolean,
)

internal class WebBoardSource(val conversation: Conversation, val path: List<String>, val view: BoardView?) {
    val fingerprint = boardContentHash(path.joinToString(","))
    val stamp = WebBoardStamp(view?.board?.id, view?.revision?.id, fingerprint, view?.settings?.revealHidden == true)

    fun requireBoard() = view ?: throw NotFoundException("Board not found")
}

internal class WebBoardAccess(private val chat: ChatService, private val conversations: ConversationRepository) {
    val repository = chat.boardRepository

    suspend fun loadConversation(id: Uuid) =
        chat.getConversationIfLoaded(id) ?: conversations.getConversationById(id, seedBaseline = false)

    suspend fun read(id: Uuid): WebBoardSource {
        val conversation = loadConversation(id)?.takeUnless { CreatorAssistantDefinition.isCreator(it.assistantId) }
            ?: throw NotFoundException("Conversation not found")
        val path = conversation.currentMessages.map { it.id.toString() }
        val view = repository.getView(id.toString(), conversation.assistantId.toString(), path)
        return WebBoardSource(conversation, path, view)
    }

    suspend fun checked(id: Uuid, source: WebBoardStamp): WebBoardSource {
        val current = read(id)
        if (current.stamp != source) sourceChangedConflict()
        return current
    }

    fun stillCurrent(source: WebBoardSource): Boolean {
        val current = chat.getConversationIfLoaded(source.conversation.id) ?: return true
        return current.assistantId == source.conversation.assistantId &&
            current.currentMessages.map { it.id.toString() } == source.path
    }

    suspend fun materialize(source: WebBoardSource) {
        chat.materializeConversation(source.conversation.id, preferredAssistantId = source.conversation.assistantId)
    }
}

internal suspend inline fun <reified T> ApplicationCall.receiveBoardRequest(
    limit: Int = MAX_BOARD_ACTION_BYTES,
): T {
    try {
        val raw = withContext(Dispatchers.IO) {
            receiveStream().use { BoardPackCodec.readBoundedUtf8(it, limit) }
        }
        BoardPackCodec.checkRawLimits(raw, limit, MAX_BOARD_ACTION_DEPTH)
        return JsonInstant.decodeFromString<T>(raw)
    } catch (e: BoardPackException) {
        throw BadRequestException(e.message ?: "Invalid board request")
    } catch (_: SerializationException) {
        throw BadRequestException("Invalid board request")
    }
}

@Serializable
private data class EditRequest(
    val source: WebBoardStamp,
    val action: String,
    val id: String = "",
    val text: String = "",
    val panel: JsonObject? = null,
    val index: Int = 0,
    val dark: Boolean = false,
)

@Serializable
private data class EditField(val id: String, val label: String, val text: String, val kind: String, val max: String?)

@Serializable
private data class EditorData(
    val fields: List<EditField>,
    val state: String?,
    val theme: String?,
    val panels: List<String>,
    val images: List<String>,
)

@Serializable
private data class HistoryEntry(
    val id: String,
    val time: Long,
    val source: String,
    val elsewhere: Boolean,
    val note: String?,
)

@Serializable
private data class RunEntry(
    val time: Long,
    val duration: Long,
    val outcome: String,
    val ops: Int,
    val error: String?,
    val request: String?,
    val report: String?,
    val output: String?,
)

@Serializable
private data class HistoryData(val history: List<HistoryEntry>, val runs: List<RunEntry>)

private fun EditRequest.operations(view: BoardView): List<BoardOp> {
    if (action == "field") {
        val field = view.editableFields().firstOrNull { it.id == id } ?: sourceChangedConflict()
        val value = when {
            field.value.isString -> JsonPrimitive(text)
            field.value.booleanOrNull != null -> JsonPrimitive(text.toBooleanStrictOrNull()
                ?: throw BadRequestException("Expected true or false"))
            else -> {
                BoardPackCodec.checkRawLimits(text, BoardLimits.STATE_BYTES, 1)
                val number = JsonInstant.parseToJsonElement(text.trim()) as? JsonPrimitive
                if (number == null || number.isString || number.content.toBigDecimalOrNull() == null) {
                    throw BadRequestException("Expected a number")
                }
                number
            }
        }
        return listOf(BoardOp.StateSet(field.replace(view.snapshot.state, value)))
    }
    if (!view.settings.revealHidden) sourceChangedConflict()
    fun parse(raw: String): JsonElement {
        BoardPackCodec.checkRawLimits(raw, BoardLimits.BOARD_BYTES, MAX_BOARD_ACTION_DEPTH)
        return JsonInstant.parseToJsonElement(raw)
    }
    val ops = when (action) {
        "state", "theme" -> {
            val obj = parse(text) as? JsonObject ?: throw BadRequestException("Expected a JSON object")
            listOf(if (action == "state") BoardOp.StateSet(obj) else BoardOp.ThemeSet(obj))
        }
        "operations" -> BoardOp.parseList(parse(text)).ifEmpty { throw BadRequestException("Expected board edits") }
        "move" -> listOf(BoardOp.PanelMove(id, index))
        "remove" -> listOf(BoardOp.PanelRemove(id))
        "panel" -> {
            val form = panel ?: throw BadRequestException("Missing panel")
            val op = if (id.isEmpty()) "panel.add" else "panel.set"
            val panelId = id.ifEmpty { "p" + Uuid.random().toString().take(8) }
            listOf(BoardOp.parse(JsonObject(form + mapOf("op" to JsonPrimitive(op), "id" to JsonPrimitive(panelId)))))
        }
        else -> throw BadRequestException("Unknown edit")
    }
    for (op in ops) {
        val existing = (op as? BoardOp.PanelSet)?.let { change -> view.snapshot.panels.find { it.id == change.id } }
        val bodies = when (op) {
            is BoardOp.PanelAdd -> if (op.type == BoardPanelType.COMPONENT) listOf(op.content, op.dock) else emptyList()
            is BoardOp.PanelSet -> if ((op.type ?: existing?.type) == BoardPanelType.COMPONENT) listOf(op.content, op.dock) else emptyList()
            else -> emptyList()
        }
        bodies.filterNotNull().filter(String::isNotBlank).forEach { parse(it) }
    }
    return expandUserOpsWithOrphanCleanup(view.snapshot, view.blobs, ops)
}

@Serializable
private data class VersionPreview(val image: String?, val truncated: Boolean, val fields: List<String>)

internal fun Route.boardEditRoutes(access: WebBoardAccess, services: WebBoardServices) {
    val repository = access.repository
    post("/editor") {
        val id = call.parameters["id"].toUuid()
        val source = call.receiveBoardRequest<WebBoardStamp>()
        val view = access.checked(id, source).requireBoard()
        val full = view.settings.revealHidden
        val fields = view.editableFields().map { field ->
            val kind = when {
                field.value.isString -> "text"
                field.value.booleanOrNull != null -> "boolean"
                else -> "number"
            }
            EditField(field.id, field.label, field.value.content, kind, field.max)
        }
        val images = if (full) withContext(Dispatchers.IO) {
            repository.listAssets(view.board.id).map { it.name }.filter { boardAssetContentType(it) != null }
        } else emptyList()
        call.response.header(HttpHeaders.CacheControl, "private, no-store")
        call.respond(EditorData(
            fields,
            if (full) JsonInstantPretty.encodeToString(JsonObject.serializer(), view.snapshot.state) else null,
            if (full) JsonInstantPretty.encodeToString(JsonObject.serializer(), view.snapshot.theme) else null,
            if (full) view.snapshot.panels.map { it.id } else emptyList(),
            images,
        ))
    }
    post("/history") {
        val id = call.parameters["id"].toUuid()
        val source = call.receiveBoardRequest<WebBoardStamp>()
        val view = access.checked(id, source).requireBoard()
        val full = view.settings.revealHidden
        val history = repository.observeHistory(view.board.id).first().map {
            HistoryEntry(it.id, it.createdAt, it.source, it.conversationId != null && it.conversationId != id.toString(),
                if (full) it.note else null)
        }
        val runs = services.worker.readLog(view.board.id).filter { it.conversationId == id.toString() }.map {
            RunEntry(it.startedAt, it.durationMs, it.outcome.name, it.ops, if (full) it.error else null,
                if (full) it.request else null, if (full) it.report else null, if (full) it.output else null)
        }
        call.response.header(HttpHeaders.CacheControl, "private, no-store")
        call.respond(HistoryData(history, runs))
    }
    post("/revision") {
        val id = call.parameters["id"].toUuid()
        val request = call.receiveBoardRequest<EditRequest>()
        val view = access.checked(id, request.source).requireBoard()
        val revision = repository.getRevision(request.id)?.takeIf { it.boardId == view.board.id }
            ?: throw NotFoundException("Revision not found")
        val snapshot = revision.toSnapshot()
        val preview = view.copy(snapshot = snapshot, revision = revision, blobs = repository.loadBlobs(view.board.id, snapshot.panels))
        call.response.header(HttpHeaders.CacheControl, "private, no-store")
        val image = if (snapshot.panels.isEmpty()) null else services.renderer.renderDraftThumbnail(
            BoardSnapshotCaptureRequest(
                boardId = view.board.id, snapshot = snapshot, blobs = preview.blobs,
                revealHidden = view.settings.revealHidden, widthPx = 640, maxHeightPx = 2048,
                themeMode = if (request.dark) BoardThemeMode.DARK else BoardThemeMode.LIGHT,
            ),
        ) ?: throw BadRequestException("Could not render this version")
        access.checked(id, request.source)
        call.respond(VersionPreview(
            image?.let { java.util.Base64.getEncoder().encodeToString(it.jpegBytes) },
            image?.truncated == true,
            preview.editableFields().map { "${it.label} · ${it.value.content}" },
        ))
    }
    post("/edit") {
        val id = call.parameters["id"].toUuid()
        val req = call.receiveBoardRequest<EditRequest>(BoardLimits.BOARD_BYTES * 2)
        val source = access.checked(id, req.source)
        val view = source.requireBoard()
        val anchor = source.path.lastOrNull()
        access.materialize(source)
        try {
            val revision = when (req.action) {
                "restore" -> repository.restore(req.id, id.toString(), anchor) { target ->
                    if (target.boardId != view.board.id) sourceChangedConflict()
                    if (repository.resolve(target.boardId, id.toString(), source.path)?.id != req.source.revisionId) sourceChangedConflict()
                    access.checked(id, req.source)
                }
                "upload" -> {
                    if (!view.settings.revealHidden) sourceChangedConflict()
                    val bytes = java.util.Base64.getDecoder().decode(req.text)
                    if (bytes.size > BoardPackCodec.MAX_SINGLE_ASSET_BYTES || bytes.size < 12 ||
                        String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" || String(bytes, 8, 4, Charsets.US_ASCII) != "WEBP"
                    ) throw BadRequestException("Expected a WebP image up to 256 KiB")
                    val name = repository.addAsset(view.board.id, "webp", bytes)
                    return@post call.respond(mapOf("name" to name))
                }
                else -> {
                    val operations = req.operations(view)
                    repository.commitOnBranch(
                        boardId = view.board.id, conversationId = id.toString(), pathMessageIds = source.path,
                        anchorMessageId = anchor, source = BoardRevisionSource.USER,
                        beforeCommit = { access.checked(id, req.source) },
                    ) { latest, _, _ ->
                        if (latest?.id != req.source.revisionId) sourceChangedConflict()
                        operations
                    }
                }
            }
            call.respond(WebBoardActionResponse(status = "ok", revisionId = revision.id))
        } catch (_: BoardRepository.SourceChanged) {
            sourceChangedConflict()
        } catch (e: BoardOpException) {
            throw BadRequestException(e.message ?: "Invalid edit")
        } catch (e: BoardPackException) {
            throw BadRequestException(e.message ?: "Invalid edit")
        } catch (_: IllegalArgumentException) {
            throw BadRequestException("Invalid value or JSON")
        }
    }
}
