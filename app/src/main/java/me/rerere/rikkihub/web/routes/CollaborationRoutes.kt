package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.GenericSubagentDefaults
import me.rerere.rikkihub.data.model.SubagentEdit
import me.rerere.rikkihub.data.model.SubagentState
import me.rerere.rikkihub.data.model.resolveCollaboration
import me.rerere.rikkihub.data.model.automaticCollaboration
import me.rerere.rikkihub.data.model.effectiveWorkspaceIds
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.SubagentPresetRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.repository.decodeSettings
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.ConflictException
import me.rerere.rikkihub.web.NotFoundException
import java.util.UUID
import kotlin.uuid.Uuid

@Serializable
private data class CollaborationState(
    val config: CollaborationConfig?,
    val effective: CollaborationConfig,
    val inherited: CollaborationConfig,
    val boardId: String?,
    val assistantId: String,
    val generation: Long,
    val problems: Map<String, String>,
    val defaultFusionId: String,
    val legacyBoard: Boolean = false,
    val boardLocked: Boolean = false,
    val previewKey: String? = null,
)

@Serializable
private data class CollaborationEdit(val config: CollaborationConfig?, val expected: CollaborationState, val chooseMode: Boolean = false)

private val legacyCollaborationFields = setOf(
    "mode", "fusionSpecialistId", "stewardModelId", "mainAware", "autoFollow", "enabledSpecialistIds", "instructions",
)
private val collaborationPreferences = setOf(
    "autoFollow", "autoContinue", "instructions", "mainAware", "autoWake", "activeWake", "peerMessaging",
)

// Older web clients post a complete pre-task configuration, including their compare-and-set
// snapshot. Fill only the newer fields they cannot represent, preserving explicit values.
internal fun withWorkSettings(value: JsonElement, current: CollaborationConfig?, preferenceEdit: Boolean = false): JsonElement {
    if (value is JsonNull) return value
    val fields = value.jsonObject
    require(fields.keys.containsAll(legacyCollaborationFields - "mainAware") ||
        preferenceEdit && current != null && fields.isNotEmpty() && fields.keys.all { it in collaborationPreferences })
    if (current == null) return value
    val defaults = JsonInstant.encodeToJsonElement(CollaborationConfig.serializer(), current).jsonObject
    return JsonObject(defaults + fields)
}

// No directory or conversation history reads during regular polling. The library versions
// travel separately with a preview request when the editor opens.
internal fun collaborationPreviewKey(
    conversation: Conversation,
    assistant: Assistant,
    board: BoardEntity?,
    workspaces: WorkspaceRepository?,
    settings: Settings,
): String {
    val route = CompanionRoute(conversation, assistant, board, emptyList(), settings)
    val effectiveIds = conversation.effectiveWorkspaceIds(settings)
    val epochsKey = effectiveIds.joinToString(",") { id ->
        val ep = workspaces?.runtimeGate?.epochsFlow(id.toString())?.value
        "$id:${ep?.viewEpoch}:${ep?.policyEpoch}"
    }
    val identity = "${route.identity}:${route.legacyBoard}:${board?.locked}:$epochsKey"
    return UUID.nameUUIDFromBytes(identity.toByteArray()).toString()
}

internal fun Route.collaborationRoutes(
    chat: ChatService,
    settings: SettingsStore,
    conversations: ConversationRepository,
    workspaces: WorkspaceRepository? = null,
) {
    fun assistant(id: Uuid): Assistant {
        return settings.settingsFlow.value.getAssistantById(id) ?: throw NotFoundException("Assistant not found")
    }

    suspend fun conversation(id: Uuid) = chat.getConversationIfLoaded(id)
        ?: conversations.getConversationById(id, seedBaseline = false)
        ?: throw NotFoundException("Conversation not found")

    suspend fun snapshot(owner: Assistant, conversation: Conversation?): CollaborationState {
        val boardId = chat.boardRepository.effectiveBoardId(conversation?.id?.toString().orEmpty(), owner.id.toString())
        val bound = boardId?.let { chat.boardRepository.getBoard(it) }
        val board = bound?.decodeSettings()
        val scope = conversation ?: Conversation(assistantId = owner.id, messageNodes = emptyList())
        val inherited = if (conversation == null) owner.copy(collaboration = null) else owner
        return CollaborationState(
            config = if (conversation == null) owner.collaboration else conversation.collaborationOverride,
            effective = scope.resolveCollaboration(owner, board),
            inherited = scope.copy(collaborationOverride = null).resolveCollaboration(inherited, board),
            boardId = boardId,
            assistantId = owner.id.toString(),
            generation = scope.generation,
            problems = emptyMap(),
            defaultFusionId = SubagentPresetRepository.archivistId,
            legacyBoard = conversation != null && bound != null && conversation.automaticCollaboration(owner),
            boardLocked = bound?.locked == true,
            previewKey = conversation?.let { collaborationPreviewKey(it, owner, bound, workspaces, settings.settingsFlow.value) },
        )
    }

    // The Web home page has no conversation id until the first explicit edit.
    post("/conversations/collaboration/subagents") {
        val body = call.receive<JsonObject>()
        val fields = setOf("action", "value", "revision")
        val draft = JsonObject(body - fields).decodeConversationMutation(NewChatDraft.serializer())
        val edit = JsonObject(body.filterKeys { it in fields }).subagentEdit()
        if (edit.action !in setOf("generic", "enabled") || edit.value == null) {
            throw BadRequestException("Expected a conversation switch")
        }
        val owner = draft.expectedAssistantId.toUuid("assistant")
        val folder = draft.folderId?.toUuid("folder")
        fun changed(): Nothing = throw ConflictException("Collaboration settings changed")
        if (settings.settingsFlow.value.assistantId != owner || !assistant(owner).enabled) changed()
        val id = Uuid.random()
        chat.addConversationReference(id)
        try {
            draft.prepare(chat, settings, id, owner, folder, ::changed)
            val state = chat.subagentState(owner, id)
            if (chat.getConversationIfLoaded(id)?.folderId != folder ||
                settings.settingsFlow.value.assistantId != owner || chat.subagentState(owner, null).revision != edit.revision
            ) changed()
            chat.editSubagents(owner, id, edit.copy(revision = state.revision))
            chat.materializeConversation(id)
            call.respond(mapOf("conversationId" to id.toString()))
        } catch (_: MutationConflictException) {
            changed()
        } finally {
            chat.removeConversationReference(id)
        }
    }

    for (scope in listOf("assistants", "conversations")) {
        route("/$scope/{id}/collaboration") {
            get {
                val id = call.parameters["id"].toUuid()
                val source = if (scope == "conversations") conversation(id) else null
                call.respond(snapshot(assistant(source?.assistantId ?: id), source))
            }
            put {
                val id = call.parameters["id"].toUuid()
                val source = if (scope == "conversations") conversation(id) else null
                val owner = assistant(source?.assistantId ?: id)
                val current = snapshot(owner, source)
                val request = try {
                    val body = call.receive<JsonObject>()
                    val expected = body.getValue("expected").jsonObject
                    val previous = JsonObject(expected + mapOf(
                        "config" to withWorkSettings(expected.getValue("config"), current.config),
                        "effective" to withWorkSettings(expected.getValue("effective"), current.effective),
                        "inherited" to withWorkSettings(expected.getValue("inherited"), current.inherited),
                    ))
                    val displayed = JsonInstant.decodeFromJsonElement(CollaborationConfig.serializer(), previous.getValue("effective"))
                    val edit = JsonObject(body + mapOf(
                        "config" to withWorkSettings(body.getValue("config"), displayed, preferenceEdit = body["chooseMode"] != JsonPrimitive(true)),
                        "expected" to previous,
                    ))
                    JsonInstant.decodeFromJsonElement(CollaborationEdit.serializer(), edit)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    throw BadRequestException("Invalid collaboration configuration")
                }
                val expected = request.expected
                if (expected.assistantId != current.assistantId || expected.generation != current.generation ||
                    expected.boardId != current.boardId
                ) throw ConflictException("Collaboration settings changed")
                try {
                    if (source == null) settings.updateAssistantCollaboration(
                        id, request.config, owner.copy(collaboration = expected.config),
                        expected.effective, request.chooseMode, current.inherited,
                    ) else chat.updateConversationCollaboration(
                        id, request.config, source.copy(collaborationOverride = expected.config), expected.effective, request.chooseMode,
                    )
                } catch (_: MutationConflictException) {
                    throw ConflictException("Collaboration settings changed")
                } catch (_: IllegalArgumentException) {
                    throw BadRequestException("Invalid collaboration configuration")
                }
                call.respond(snapshot(assistant(owner.id), if (source == null) null else conversation(id)))
            }
        }
    }
}

@Serializable
private data class WebSubagents(val state: SubagentState, val generating: Boolean)

private fun JsonObject.subagentEdit(): SubagentEdit = try {
    val body = this
    val revision = (body["revision"] as JsonPrimitive).also { require(it.isString && it.content.isNotBlank()) }.content
    val action = (body["action"] as JsonPrimitive).content
    when (action) {
        "source" -> {
            require(body.keys == setOf("action", "revision", "source", "recipient", "value"))
            val value = body["value"] as JsonPrimitive
            require(value == JsonNull || !value.isString && value.booleanOrNull != null)
            val source = body["source"] as JsonPrimitive
            val recipient = body["recipient"] as JsonPrimitive
            require(source.isString && recipient.isString)
            SubagentEdit(revision, action, value.booleanOrNull, source = source.content, recipient = recipient.content)
        }
        "enabled", "generic" -> {
            require(body.keys == setOf("action", "revision", "value"))
            val value = body["value"] as JsonPrimitive
            require(value == JsonNull || !value.isString && value.booleanOrNull != null)
            SubagentEdit(revision, action, value.booleanOrNull)
        }
        "defaults" -> {
            require(body.keys == setOf("action", "revision", "defaults"))
            val defaults = body.getValue("defaults").jsonObject
            val flags = setOf("webSearch", "webRead", "externalRead", "memoryRead", "memoryWrite")
            require(defaults.keys - flags - "cliEffort" == setOf("modelId", "allowContext", "requireApproval"))
            val model = defaults.getValue("modelId") as JsonPrimitive
            require(model == JsonNull || model.isString && Uuid.parseOrNull(model.content) != null)
            defaults["cliEffort"]?.let { effort ->
                val value = effort as JsonPrimitive
                require(value == JsonNull || value.isString)
            }
            for (name in defaults.keys - "modelId" - "cliEffort") {
                val flag = defaults.getValue(name) as JsonPrimitive
                require(!flag.isString && flag.booleanOrNull != null)
            }
            SubagentEdit(
                revision, action,
                defaults = JsonInstant.decodeFromJsonElement(GenericSubagentDefaults.serializer(), defaults),
            )
        }
        else -> throw IllegalArgumentException()
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    throw BadRequestException("Invalid subagent action")
}

internal fun Route.subagentRoutes(
    chat: ChatService,
    conversations: ConversationRepository,
) {
    for (scope in listOf("assistants", "conversations")) {
        suspend fun ApplicationCall.respondSubagents(edit: SubagentEdit?) {
            val id = parameters["id"].toUuid()
            val chatId = id.takeIf { scope == "conversations" }
            val owner = if (chatId == null) id else {
                (chat.getConversationIfLoaded(id) ?: conversations.getConversationById(id, seedBaseline = false))?.assistantId
                    ?: throw NotFoundException("Conversation not found")
            }
            if (chatId != null && edit?.action == "defaults" || chatId == null && edit?.action == "inherit") {
                throw BadRequestException("Invalid subagent settings scope")
            }
            val generating = chatId != null && chat.getGenerationJobStateFlow(id).first() != null
            if (generating && edit != null) throw ConflictException("Generation in progress")
            val state = try {
                if (edit == null) chat.subagentState(owner, chatId) else chat.editSubagents(owner, chatId, edit)
            } catch (_: MutationConflictException) {
                throw ConflictException("Subagent settings changed")
            } catch (_: IllegalArgumentException) {
                throw BadRequestException("Subagent action unavailable")
            }
            response.header(HttpHeaders.CacheControl, "private, no-store")
            respond(WebSubagents(state, generating))
        }
        route("/$scope/{id}/collaboration/subagents") {
            get { call.respondSubagents(null) }
            put { call.respondSubagents(call.receive<JsonObject>().subagentEdit()) }
        }
    }
}
