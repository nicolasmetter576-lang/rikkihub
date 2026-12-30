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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.tools.GENERIC_EXPERT_ID
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPresets
import me.rerere.rikkihub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.files.extractUploadRelativePath
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.effectiveWorkspaceIds
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.resolveSafeLocalFile
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.ContextEdit
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.ContextPreferences
import me.rerere.rikkihub.service.ExtractedDeliveryClip
import me.rerere.rikkihub.service.HistoryChoice
import me.rerere.rikkihub.service.HistoryRef
import me.rerere.rikkihub.service.WorkspaceTarget
import me.rerere.rikkihub.service.agyFileDigest
import me.rerere.rikkihub.service.attachmentDigest
import me.rerere.rikkihub.ui.hooks.DraftInsertion
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.CodedApiException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.dto.clipStamp
import me.rerere.rikkihub.web.dto.deliverySource
import okio.utf8Size
import java.io.IOException
import kotlin.uuid.Uuid

@Serializable
private data class PreviewDraft(
    val role: String,
    val parts: List<UIMessagePart> = emptyList(),
    val expectedWorkspace: WorkspaceTarget? = null,
    val historyChoice: HistoryChoice? = null,
    val historySelection: List<HistoryRef>? = null,
)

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

internal suspend fun resolveDeliveryClip(
    nodes: List<MessageNode>,
    anchorId: Uuid,
    inputIndex: Int,
    files: FilesManager?,
    expected: UIMessage.CliInput,
): ExtractedDeliveryClip? = withContext(Dispatchers.IO) {
    val anchor = nodes.singleOrNull { it.currentMessage.id == anchorId }?.currentMessage ?: return@withContext null
    val item = anchor.cliInput.getOrNull(inputIndex)?.takeIf { it == expected } ?: return@withContext null
    val retained = item.retainedBytes ?: return@withContext null
    if (retained !in 0L until item.totalBytes || item.field != null && item.field != "text") return@withContext null
    val identity = item.deliverySource()
    if (identity != null && anchor.cliInput.any {
            (it.retainedBytes ?: -1L) > retained && it.deliverySource() == identity
        }
    ) return@withContext null
    val source = nodes.singleOrNull { it.currentMessage.id == item.messageId }?.currentMessage ?: return@withContext null
    val slot = item.part
    val part = if (slot == null) source.parts.singleOrNull() else source.parts.getOrNull(slot)
    val text = when (part) {
        is UIMessagePart.Text -> part.text.takeIf { item.kind in setOf("text", "history", "request") }
        is UIMessagePart.Document -> {
            if (item.kind != "document" || files == null || item.sha256.isBlank()) return@withContext null
            val path = extractUploadRelativePath(part.url) ?: return@withContext null
            val entity = files.getByRelativePath(path) ?: return@withContext null
            val file = files.resolveUploadFile(entity) ?: return@withContext null
            if (part.url.startsWith("file:") && resolveSafeLocalFile(part.url, listOf(files.uploadDir())) != file) {
                return@withContext null
            }
            try {
                // A replacement can have the same length and mtime as the previous parse cache entry.
                val digest = file.attachmentDigest()
                if (part.agyFileDigest?.let { it != digest } == true) return@withContext null
                var unavailable = false
                val content = DocumentAsPromptTransformer.readDocumentContent(
                    part.copy(url = "${part.url}#$digest"), file = file,
                ) { unavailable = true }
                content.takeUnless { unavailable || file.attachmentDigest() != digest }
            } catch (_: IOException) {
                null
            }
        }
        else -> null
    } ?: return@withContext null
    if (text.isEmpty()) return@withContext null
    if (item.sha256.isBlank()) {
        return@withContext if (source.parts.size == 1) ExtractedDeliveryClip(text, exactMissing = false) else null
    }
    if (text.utf8Size() != item.totalBytes || CliPrompts.hash(text) != item.sha256) {
        return@withContext null
    }
    val tail = DraftInsertion.extractMissingSuffix(text, retained)
    if (tail.utf8Size() != item.totalBytes - retained) return@withContext null
    ExtractedDeliveryClip(tail, exactMissing = true)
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
        get("/delivery/{anchorId}/{inputIndex}") {
            val id = call.contextId()
            val anchor = call.parameters["anchorId"].toUuid("message id")
            val index = call.parameters["inputIndex"]?.toIntOrNull()?.takeIf { it >= 0 }
                ?: throw BadRequestException("Invalid delivery index")
            val stamp = call.request.queryParameters["expectedStamp"] ?: throw BadRequestException("Missing delivery stamp")
            fun changed(): Nothing = throw CodedApiException(HttpStatusCode.Conflict, "DELIVERY_CHANGED", "Delivery changed")
            val current = chat.getConversationIfLoaded(id) ?: conversations.getConversationById(id, seedBaseline = false)
                ?: throw NotFoundException("Conversation not found")
            val inputs = current.messageNodes.singleOrNull { it.currentMessage.id == anchor }?.currentMessage?.cliInput
                ?: changed()
            val item = inputs.getOrNull(index)
                ?.takeIf { it.clipStamp(anchor, index) == stamp } ?: changed()
            val clip = resolveDeliveryClip(current.messageNodes, anchor, index, files, item)
                ?: throw NotFoundException("Original material unavailable")
            val latest = chat.getConversationIfLoaded(id) ?: conversations.getConversationById(id, seedBaseline = false)
                ?: changed()
            if (latest !== current) {
                val source = current.messageNodes.single { it.currentMessage.id == item.messageId }.currentMessage
                if (latest.generation != current.generation || latest.replyEpoch != current.replyEpoch ||
                    latest.messageNodes.singleOrNull { it.currentMessage.id == anchor }?.currentMessage?.cliInput != inputs ||
                    latest.messageNodes.singleOrNull { it.currentMessage.id == source.id }?.currentMessage?.parts != source.parts
                ) changed()
            }
            call.respond(buildJsonObject {
                put("text", clip.text)
                put("exactMissing", clip.exactMissing)
            })
        }

        get("/roles") {
            val id = call.contextId()
            val conversation = chat.getConversationIfLoaded(id) ?: conversations.managedRow(id)
                ?: throw NotFoundException("Conversation not found")
            val audience = chat.boardSteward?.route(conversation)
            val local = audience?.let { route ->
                conversation.effectiveWorkspaceIds(route.settings).flatMap { wsId ->
                    workspaces?.getById(wsId.toString())
                        ?.let { WorkspaceSubagentPresets.tryParse(it.subagentPresets) }
                        .orEmpty()
                        .filter { it.libraryPresetId == null }
                }
            }.orEmpty()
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
            val draft = call.receive<JsonObject>().decodeConversationMutation(PreviewDraft.serializer())
            checkRole(draft.role)
            if (draft.role != "main" && (draft.historyChoice != null || draft.historySelection != null)) {
                throw BadRequestException("History selection requires the main conversation")
            }
            val parts = files.contextDraftParts(draft.parts)
            val preview = try {
                chat.inspectContext(
                    id, draft.role, parts, expectedWorkspace = draft.expectedWorkspace,
                    historyChoice = draft.historyChoice, historySelection = draft.historySelection,
                )
            } catch (conflict: MutationConflictException) {
                conflict.sendConflict()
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
            val impact = if (call.request.queryParameters["deletionImpact"] == "true") {
                try {
                    chat.messageDeletionImpact(id, messageId)
                } catch (conflict: MutationConflictException) {
                    conflict.sendConflict("HISTORY_EDIT_CHANGED")
                }
            } else null
            val related = ContextJournal.hasRelated(id, messageId)
            call.respond(buildJsonObject {
                put("related", related)
                if (impact != null && impact.count > 0) {
                    putJsonObject("deletionImpact") {
                        put("count", impact.count)
                        put("stamp", impact.stamp)
                    }
                }
            })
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
