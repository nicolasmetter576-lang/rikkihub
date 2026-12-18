package me.rerere.rikkihub.web.routes

import android.net.Uri
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.tools.GENERIC_EXPERT_ID
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPresets
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.ContextEdit
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.ContextPreferences
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.CodedApiException
import me.rerere.rikkihub.web.NotFoundException
import kotlin.uuid.Uuid

@Serializable
private data class PreviewDraft(val role: String, val parts: List<UIMessagePart> = emptyList())

@Serializable
private data class RecordSearch(
    val query: String = "",
    val anchor: String? = null,
    val offset: Int = 0,
    val runId: String? = null,
)

@Serializable
private data class RecordSettings(
    val enabled: Boolean,
    val optedOut: Boolean,
    val capacityMiB: Int,
    val previous: ContextPreferences,
    val archive: Boolean? = null,
)

@Serializable
private data class RecordGroup(val group: String, val locked: Boolean? = null)

internal suspend fun FilesManager?.uploadedPart(fileId: Long): UIMessagePart {
    val (entity, file) = this?.resolveUploadEntity(fileId) ?: throw BadRequestException("Upload unavailable")
    val url = Uri.fromFile(file).toString()
    val mime = entity.mimeType
    return when {
        mime.startsWith("image/") -> UIMessagePart.Image(url)
        mime.startsWith("video/") -> UIMessagePart.Video(url)
        mime.startsWith("audio/") -> UIMessagePart.Audio(url)
        else -> UIMessagePart.Document(url, entity.displayName, mime)
    }
}

// A preview can expose extracted file contents. Only the managed upload identifies an attachment.
internal suspend fun FilesManager?.contextDraftParts(parts: List<UIMessagePart>): List<UIMessagePart> =
    parts.map { part ->
        when (part) {
            is UIMessagePart.Text -> UIMessagePart.Text(part.text)
            is UIMessagePart.Image, is UIMessagePart.Video, is UIMessagePart.Audio, is UIMessagePart.Document -> {
                val id = (part.metadata?.get("fileId") as? JsonPrimitive)?.longOrNull
                    ?: throw BadRequestException("Expected an uploaded file")
                uploadedPart(id)
            }
            else -> throw BadRequestException("Unsupported draft part")
        }
    }

internal fun Route.contextRoutes(
    chat: ChatService,
    conversations: ConversationRepository,
    files: FilesManager?,
    workspaces: WorkspaceRepository?,
) {
    suspend fun ApplicationCall.contextId(): Uuid {
        val id = parameters["id"].toUuid("conversation id")
        response.header(HttpHeaders.CacheControl, "no-store")
        if (!conversations.existsConversationById(id)) throw NotFoundException("Conversation not found")
        return id
    }

    fun checkRole(role: String) {
        if (role != "main" && role != "companion" &&
            !(role.startsWith("expert:") && Uuid.parseOrNull(role.substringAfter(':')) != null)
        ) throw BadRequestException("Invalid context role")
    }

    route("/{id}/context") {
        get("/roles") {
            val id = call.contextId()
            val conversation = chat.getConversationIfLoaded(id) ?: conversations.managedRow(id)
                ?: throw NotFoundException("Conversation not found")
            val audience = chat.boardSteward?.route(conversation)
            val local = audience?.assistant?.workspaceId?.let { workspaces?.getById(it.toString()) }
                ?.let { WorkspaceSubagentPresets.tryParse(it.subagentPresets) }
                .orEmpty().filter { it.libraryPresetId == null }
            val names = buildMap {
                put("main", "")
                if (audience != null) {
                    if (audience.mode != CollaborationMode.SOLO) put("companion", audience.specialist?.name.orEmpty())
                    put("expert:$GENERIC_EXPERT_ID", "")
                    for (preset in audience.presets + local) {
                        if (preset.enabled) put("expert:${preset.id}", preset.name)
                    }
                }
            }
            call.respond(names)
        }

        post("/preview") {
            val id = call.contextId()
            val draft = call.receive<PreviewDraft>()
            checkRole(draft.role)
            val parts = files.contextDraftParts(draft.parts)
            val preview = try {
                chat.inspectContext(id, draft.role, parts)
            } catch (_: IllegalArgumentException) {
                throw BadRequestException("Context unavailable")
            }
            call.respond(preview)
        }

        put("/policy") {
            val id = call.contextId()
            val edit = call.receive<ContextEdit>()
            checkRole(edit.role)
            edit.alsoApplyTo.forEach(::checkRole)
            if (edit.policy.compressionHint?.let { it <= 0 } == true) throw BadRequestException("Invalid reference")
            try {
                chat.editContext(id, edit)
            } catch (_: IllegalArgumentException) {
                throw CodedApiException(HttpStatusCode.Conflict, "CONTEXT_CHANGED", "Refresh the preview")
            }
            call.respond(HttpStatusCode.NoContent)
        }

        // Keep search text out of URLs and request logs.
        post("/records") {
            val id = call.contextId()
            val search = call.receive<RecordSearch>()
            if (search.offset < 0) throw BadRequestException("Invalid offset")
            if (search.runId != null && (search.query.isNotEmpty() || search.anchor != null || search.offset != 0)) {
                throw BadRequestException("An exact run lookup cannot be combined with a group search")
            }
            call.respond(ContextJournal.page(id, search.query, search.anchor, search.offset, search.runId))
        }

        get("/related/{messageId}") {
            val id = call.contextId()
            val messageId = call.parameters["messageId"].toUuid("message id")
            call.respond(mapOf("related" to ContextJournal.hasRelated(id, messageId)))
        }

        get("/entries/{sequence}") {
            val id = call.contextId()
            val sequence = call.parameters["sequence"]?.toLongOrNull()
                ?: throw BadRequestException("Invalid entry")
            val text = ContextJournal.read(id, sequence) ?: throw NotFoundException("Entry unavailable")
            call.respond(mapOf("text" to text))
        }

        put("/preferences") {
            val id = call.contextId()
            val settings = call.receive<RecordSettings>()
            if (settings.capacityMiB !in 1..32768) throw BadRequestException("Invalid capacity")
            try {
                ContextJournal.configure(id, settings.enabled, settings.optedOut, settings.capacityMiB, settings.previous, settings.archive)
            } catch (_: IllegalArgumentException) {
                throw CodedApiException(HttpStatusCode.Conflict, "CONTEXT_PREFERENCES_CHANGED", "Refresh the recording settings")
            }
            call.respond(HttpStatusCode.NoContent)
        }

        put("/lock") {
            val id = call.contextId()
            val request = call.receive<RecordGroup>()
            ContextJournal.lock(id, request.group, request.locked ?: throw BadRequestException("Missing lock state"))
            call.respond(HttpStatusCode.NoContent)
        }

        post("/remove") {
            val id = call.contextId()
            val request = call.receive<RecordGroup>()
            try {
                ContextJournal.remove(id, request.group)
            } catch (_: IllegalArgumentException) {
                throw CodedApiException(HttpStatusCode.Conflict, "CONTEXT_LOCKED", "Unlock this turn before removing it")
            }
            call.respond(HttpStatusCode.NoContent)
        }

        post("/clear-unlocked") {
            ContextJournal.clearUnlocked(call.contextId())
            call.respond(HttpStatusCode.NoContent)
        }
    }
}
