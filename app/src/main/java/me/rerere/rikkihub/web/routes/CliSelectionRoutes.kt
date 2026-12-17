package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliPermissionMode
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.mutation.ConversationBusyException
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.resolveInitialCliSession
import me.rerere.rikkihub.web.CodedApiException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.WebAuthConfig
import me.rerere.rikkihub.web.canAccessConversationDetails
import me.rerere.rikkihub.web.requireCliControlAllowed
import me.rerere.rikkihub.web.toAssistantUuid
import kotlin.uuid.Uuid

@Serializable
private data class CliAgentChoice(val id: String, val name: String, val builtIn: Boolean, val installed: Boolean?)

@Serializable
private data class CliChoices(
    val agents: List<CliAgentChoice>,
    val available: Boolean,
    val reason: String?,
    val shared: Boolean,
    val defaultAgentId: String?,
    val effectiveAgentId: String?,
    val permissionMode: CliPermissionMode?,
    val revision: Long?,
    val generation: Long?,
    val hasHistory: Boolean,
)

@Serializable
private data class SelectCliRequest(
    val assistantId: String,
    val conversationId: String? = null,
    val expectedAgentId: String,
    val expectedRevision: Long? = null,
    val expectedGeneration: Long? = null,
    val newChat: Boolean,
    val agentId: String,
    val folderId: String? = null,
    val initialTitle: String? = null,
    val modeInjectionIds: List<String>? = null,
    val lorebookIds: List<String>? = null,
    val diceIds: List<String>? = null,
)

@Serializable
private data class CliDefaultRequest(
    val assistantId: String,
    val agentId: String,
    val expectedDefaultAgentId: String,
    val expectedRevision: Long,
    val expectedGeneration: Long,
    val enabled: Boolean,
)

private fun cliChanged(): Nothing =
    throw CodedApiException(HttpStatusCode.Conflict, "CLI_CHANGED", "CLI selection changed")

private data class CliSource(
    val settings: Settings,
    val assistant: Assistant,
    val conversation: Conversation?,
    val hostId: String?,
    val remote: Boolean,
) {
    val shared = assistant.workspaceId == null
    val hasHistory = conversation?.messageNodes?.isNotEmpty() == true
    val agentId = if (conversation != null) conversation.cliSession?.agentId else resolveInitialCliSession(
        override = null,
        assistant = assistant,
        remoteWorkspace = remote,
        sharedCliAvailable = shared && hostId != null,
    )?.agentId

    fun checkSelection(expectedAgentId: String, revision: Long?, generation: Long?) {
        if (agentId.orEmpty() != expectedAgentId ||
            conversation?.revision != revision || conversation?.generation != generation
        ) cliChanged()
    }
}

internal fun Route.cliSelectionRoutes(
    chat: ChatService,
    conversations: ConversationRepository,
    store: SettingsStore,
    workspaces: WorkspaceRepository,
    auth: () -> WebAuthConfig,
) {
    suspend fun source(assistantId: Uuid, conversationId: Uuid?): CliSource {
        val settings = store.settingsFlow.value
        val assistant = settings.getAssistantById(assistantId)?.takeIf { it.enabled } ?: cliChanged()
        if (CreatorAssistantDefinition.isCreator(assistantId) ||
            conversationId == null && settings.assistantId != assistantId
        ) cliChanged()
        val conversation = conversationId?.let { id ->
            // The lightweight row has no message nodes, even when the conversation has history.
            val current = chat.getConversationIfLoaded(id)?.takeIf { conversations.existsConversationById(id) }
                ?: conversations.getConversationById(id, seedBaseline = false)
                ?: throw NotFoundException("Conversation not found")
            if (current.assistantId != assistantId) cliChanged()
            current
        }
        val workspace = assistant.workspaceId?.let { workspaces.getById(it.toString()) }
        val hostId = if (assistant.workspaceId == null) {
            workspaces.resolveSharedCliWorkspaceId(settings.sharedCliWorkspaceId)
        } else workspace?.takeUnless { it.remoteEnabled }?.id
        return CliSource(settings, assistant, conversation, hostId, workspace?.remoteEnabled == true)
    }

    get("/cli/choices") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val query = call.request.queryParameters
        val current = source(query["assistantId"].toAssistantUuid(), query["conversationId"]?.toUuid("conversation id"))
        val reason = when {
            !call.canAccessConversationDetails(auth()) -> "forbidden"
            current.remote -> "remote"
            current.hostId == null -> "missing"
            else -> null
        }
        val agents = CliAgent.all(current.settings)
        val installed = if (reason == null && current.hostId != null && query["probe"] == "true") {
            requireCliControlAllowed(auth())
            try {
                workspaces.installedExecutables(current.hostId, agents.map { it.executable }.distinct())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        } else null
        call.respond(CliChoices(
            agents = agents.map { CliAgentChoice(it.id, it.name, it.builtIn, installed?.contains(it.executable)) },
            available = reason == null,
            reason = reason,
            shared = current.shared,
            defaultAgentId = current.assistant.defaultCliAgentId,
            effectiveAgentId = current.agentId,
            permissionMode = current.conversation?.cliSession?.permissionMode,
            revision = current.conversation?.revision,
            generation = current.conversation?.generation,
            hasHistory = current.hasHistory,
        ))
    }

    post("/cli/select") {
        requireCliControlAllowed(auth())
        val request = call.receive<SelectCliRequest>()
        val assistantId = request.assistantId.toAssistantUuid()
        val current = source(assistantId, request.conversationId?.toUuid("conversation id"))
        current.checkSelection(request.expectedAgentId, request.expectedRevision, request.expectedGeneration)
        val previous = current.conversation
        if (request.newChat != (previous == null || current.hasHistory)) cliChanged()
        val target = request.agentId.ifEmpty { null }
        val settings = current.settings
        if (target != null && (current.hostId == null || CliAgent.find(settings, target) == null)) cliChanged()
        if (previous != null) {
            if (target == current.agentId) return@post call.respond(mapOf("conversationId" to previous.id.toString()))
            chat.managementBusyReason(previous.id)?.let { throw ConversationBusyException(previous.id.toString(), listOf(it)) }
            if (!current.hasHistory) {
                try {
                    chat.setConversationCli(previous.id, target, expected = previous)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IllegalStateException) {
                    cliChanged()
                }
                return@post call.respond(mapOf("conversationId" to previous.id.toString()))
            }
        }

        val id = Uuid.random()
        chat.addConversationReference(id)
        try {
            // An explicit ordinary chat must override the assistant's CLI default as well.
            chat.prepareNewCliConversation(id, target?.let {
                CliAgent.initialSession(
                    agentId = it,
                    defaultPermissionMode = settings.defaultCliPermissionMode,
                    assistantPermissionMode = current.assistant.defaultCliPermissionMode,
                    currentPermissionMode = previous?.cliSession?.permissionMode,
                    agentDefaults = settings.cliAgentDefaults,
                    usesSharedWorkspace = current.shared,
                )
            })
            chat.prepareChat(id, preferredAssistantId = assistantId)
            val draft = chat.getConversationIfLoaded(id) ?: cliChanged()
            if (draft.assistantId != assistantId || draft.cliSession?.agentId != target) cliChanged()
            if (previous == null) {
                request.folderId?.toUuid("folder")?.let { folder ->
                    chat.updateDraftConversationFolder(id, folder)
                    if (chat.getConversationIfLoaded(id)?.folderId != folder) cliChanged()
                }
                applyInitialConversationInjections(chat, store, id, request.modeInjectionIds, request.lorebookIds, request.diceIds)
                request.initialTitle?.trim()?.takeIf { it.isNotEmpty() }?.let { chat.updateDraftConversationTitle(id, it) }
            }
            val latest = source(assistantId, previous?.id)
            latest.checkSelection(request.expectedAgentId, request.expectedRevision, request.expectedGeneration)
            if (current.hostId != latest.hostId || current.shared != latest.shared ||
                target != null && CliAgent.find(latest.settings, target) == null
            ) cliChanged()
            chat.materializeConversation(id, preferredAssistantId = assistantId)
            call.respond(mapOf("conversationId" to id.toString()))
        } finally {
            chat.removeConversationReference(id)
        }
    }

    post("/{id}/cli/default") {
        requireCliControlAllowed(auth())
        val request = call.receive<CliDefaultRequest>()
        val id = call.parameters["id"].toUuid("conversation id")
        val assistantId = request.assistantId.toAssistantUuid()
        val current = source(assistantId, id)
        current.checkSelection(request.agentId, request.expectedRevision, request.expectedGeneration)
        val cli = current.conversation?.cliSession ?: cliChanged()
        if (request.enabled && current.hostId == null) cliChanged()
        store.update { settings ->
            val assistant = settings.getAssistantById(assistantId) ?: cliChanged()
            if (!assistant.enabled || assistant.workspaceId != current.assistant.workspaceId ||
                assistant.defaultCliAgentId.orEmpty() != request.expectedDefaultAgentId ||
                assistant.defaultCliPermissionMode != current.assistant.defaultCliPermissionMode ||
                request.enabled && CliAgent.find(settings, cli.agentId) == null ||
                !request.enabled && assistant.defaultCliAgentId != cli.agentId
            ) cliChanged()
            val updated = assistant.copy(
                defaultCliAgentId = cli.agentId.takeIf { request.enabled },
                defaultCliPermissionMode = cli.permissionMode.takeIf { request.enabled && it != settings.defaultCliPermissionMode },
            )
            settings.copy(assistants = settings.assistants.map { if (it.id == assistantId) updated else it })
        }
        call.respond(mapOf("status" to "ok"))
    }
}
