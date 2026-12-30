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
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.FREEHAND_AGY_UNAVAILABLE
import me.rerere.rikkihub.data.cli.withCliDefault
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliPermissionMode
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.effectiveAssistant
import me.rerere.rikkihub.data.model.effectivePrimaryWorkspaceId
import me.rerere.rikkihub.data.model.isLockedToEmptyWorkspace
import me.rerere.rikkihub.data.mutation.ConversationBusyException
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.resolveInitialCliSession
import me.rerere.rikkihub.web.CodedApiException
import me.rerere.rikkihub.web.NotFoundException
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
    val workspaceMode: String?,
    val workspaceId: String?,
    val runtimeGeneration: String?,
    val effectiveFreehand: Boolean,
    val defaultFreehand: Boolean,
    val currentIdentityLabel: String?,
    val canOpenFreehandNewChat: Boolean,
    val unavailableReason: String?,
)

@Serializable
private data class SelectCliRequest(
    val assistantId: String,
    val conversationId: String? = null,
    val expectedAgentId: String,
    val freehand: Boolean? = null,
    val expectedFreehand: Boolean? = null,
    val expectedWorkspaceId: String? = null,
    val expectedWorkspaceMode: String? = null,
    val expectedRuntimeGeneration: String? = null,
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
    val expectedFreehand: Boolean? = null,
    val expectedDefaultFreehand: Boolean? = null,
    val expectedWorkspaceId: String? = null,
    val expectedWorkspaceMode: String? = null,
    val expectedRuntimeGeneration: String? = null,
    val expectedRevision: Long,
    val expectedGeneration: Long,
    val enabled: Boolean,
)

private fun cliChanged(): Nothing =
    throw CodedApiException(HttpStatusCode.Conflict, "CLI_CHANGED", "CLI selection changed")

internal fun checkCliSelectionIdentity(
    currentFreehand: Boolean, expectedFreehand: Boolean?, target: String?, workspaceMode: WorkspaceMode?,
) {
    if (expectedFreehand != null && currentFreehand != expectedFreehand ||
        expectedFreehand == null && (currentFreehand || target == CliAgent.AGY && workspaceMode == WorkspaceMode.FREEHAND)
    ) cliChanged()
}

private data class CliSource(
    val settings: Settings,
    val assistant: Assistant,
    val conversation: Conversation?,
    val hostId: String?,
    val workspace: WorkspaceEntity?,
    val runtimeGeneration: String?,
    val mode: AgyProfileMode,
) {
    val effectiveAssistant = conversation?.effectiveAssistant(settings) ?: assistant
    val effectivePrimaryId = if (conversation != null) {
        conversation.effectivePrimaryWorkspaceId(settings)
    } else {
        assistant.workspaceId
    }
    val lockedEmpty = conversation?.isLockedToEmptyWorkspace == true
    val remote = workspace?.remoteEnabled == true
    val localFreehand = !remote && workspace?.mode == WorkspaceMode.FREEHAND
    val shared = !lockedEmpty && effectivePrimaryId == null
    val hasHistory = conversation?.messageNodes?.isNotEmpty() == true
    val initial = resolveInitialCliSession(
        override = null,
        assistant = effectiveAssistant,
        remoteWorkspace = remote,
        sharedCliAvailable = shared && hostId != null,
        workspace = workspace,
        agyDefaultProfileMode = mode,
        defaultPermissionMode = settings.defaultCliPermissionMode,
        agentDefaults = settings.cliAgentDefaults,
    )
    val cli = if (conversation == null) initial else conversation.cliSession
    val agentId = cli?.agentId
    val freehand = cli?.isFreehandAgy == true
    val defaultFreehand = initial?.isFreehandAgy == true

    fun checkWorkspace(id: String?, expectedMode: String?, generation: String?) {
        if (id != null && id != workspace?.id || expectedMode != null && expectedMode != workspace?.mode?.id ||
            generation != null && generation != runtimeGeneration
        ) cliChanged()
    }

    fun checkSelection(expectedAgentId: String, revision: Long?, generation: Long?) {
        if (agentId.orEmpty() != expectedAgentId ||
            conversation?.revision != revision || conversation?.generation != generation
        ) cliChanged()
    }
}

internal enum class CliSwitch { KEEP, IN_PLACE, NEW_CHAT }

internal fun cliSwitch(
    previous: Conversation?, target: String?, freehand: Boolean, workspaceId: String?, newChat: Boolean,
): CliSwitch {
    val history = previous?.messageNodes?.isNotEmpty() == true
    if (newChat != (previous == null || history)) cliChanged()
    if (previous == null) return CliSwitch.NEW_CHAT
    val current = previous.cliSession
    if (target == current?.agentId && freehand == (current?.isFreehandAgy == true) &&
        (!freehand || current?.freehandWorkspaceId == workspaceId)
    ) return CliSwitch.KEEP
    return if (history) CliSwitch.NEW_CHAT else CliSwitch.IN_PLACE
}

internal fun Route.cliSelectionRoutes(
    chat: ChatService,
    conversations: ConversationRepository,
    store: SettingsStore,
    workspaces: WorkspaceRepository,
) {
    suspend fun source(assistantId: Uuid, conversationId: Uuid?): CliSource {
        val settings = store.settingsFlow.value
        val assistant = settings.getAssistantById(assistantId)?.takeIf { it.enabled } ?: cliChanged()
        if (conversationId == null && settings.assistantId != assistantId) cliChanged()
        val conversation = conversationId?.let { id ->
            // The lightweight row has no message nodes, even when the conversation has history.
            val current = chat.getConversationIfLoaded(id)?.takeIf { conversations.existsConversationById(id) }
                ?: conversations.getConversationById(id, seedBaseline = false)
                ?: throw NotFoundException("Conversation not found")
            if (current.assistantId != assistantId) cliChanged()
            current
        }
        val effectivePrimaryId = if (conversation != null) {
            conversation.effectivePrimaryWorkspaceId(settings)
        } else {
            assistant.workspaceId
        }
        val lockedEmpty = conversation?.isLockedToEmptyWorkspace == true
        val workspace = effectivePrimaryId?.let { workspaces.getById(it.toString()) }
        val hostId = when {
            lockedEmpty -> null
            effectivePrimaryId == null -> workspaces.resolveSharedCliWorkspaceId(settings.sharedCliWorkspaceId)
            else -> workspace?.takeUnless { it.remoteEnabled }?.id
        }
        return CliSource(settings, assistant, conversation, hostId, workspace,
            hostId?.let { workspaces.cliHostGeneration(it) }, chat.agyDefaultMode(workspace))
    }

    get("/cli/choices") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val query = call.request.queryParameters
        val current = source(query["assistantId"].toAssistantUuid(), query["conversationId"]?.toUuid("conversation id"))
        val reason = when {
            current.lockedEmpty -> "locked_empty"
            current.remote -> "remote"
            current.hostId == null -> "missing"
            else -> null
        }
        val agents = CliAgent.all(current.settings)
        val installed = if (reason == null && current.hostId != null && query["probe"] == "true") {
            try {
                workspaces.installedExecutables(current.hostId, agents.map { it.executable }.distinct())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        } else null
        val identity = when {
            current.freehand -> AgyProfileMode.FREEHAND
            current.agentId != CliAgent.AGY -> null
            current.conversation != null -> chat.resolveCliProfileMode(current.conversation)
            else -> current.cli?.profileMode ?: current.mode
        }
        val unavailable = when {
            current.freehand && current.cli?.belongsToFreehandWorkspace(current.effectiveAssistant, current.workspace) != true -> FREEHAND_AGY_UNAVAILABLE
            current.remote -> "这台电脑不支持从这里启动 Antigravity。"
            current.workspace == null -> "使用 Freehand 需要绑定本机工作区。"
            !current.localFreehand -> "当前工作区未开启 Freehand。"
            installed != null && "agy" !in installed -> "手机上尚未安装 Antigravity。"
            else -> null
        }
        call.respond(CliChoices(
            agents = agents.map { CliAgentChoice(it.id, it.name, it.builtIn, installed?.contains(it.executable)) },
            available = reason == null,
            reason = reason,
            shared = current.shared,
            defaultAgentId = current.assistant.defaultCliAgentId,
            effectiveAgentId = current.agentId,
            permissionMode = current.cli?.permissionMode,
            workspaceMode = current.workspace?.mode?.id,
            workspaceId = current.workspace?.id,
            runtimeGeneration = current.runtimeGeneration,
            effectiveFreehand = current.freehand,
            defaultFreehand = current.defaultFreehand,
            currentIdentityLabel = identity?.name?.lowercase(),
            canOpenFreehandNewChat = current.localFreehand && current.hasHistory &&
                (!current.freehand || current.cli?.freehandWorkspaceId != current.workspace?.id),
            unavailableReason = unavailable,
            revision = current.conversation?.revision,
            generation = current.conversation?.generation,
            hasHistory = current.hasHistory,
        ))
    }

    val creating = ConcurrentHashMap<SelectCliRequest, CompletableDeferred<Uuid>>()
    post("/cli/select") {
        val request = call.receive<JsonObject>().decodeConversationMutation(SelectCliRequest.serializer())
        val assistantId = request.assistantId.toAssistantUuid()
        val current = source(assistantId, request.conversationId?.toUuid("conversation id"))
        current.checkSelection(request.expectedAgentId, request.expectedRevision, request.expectedGeneration)
        val previous = current.conversation
        val target = request.agentId.ifEmpty { null }
        val targetFreehand = request.freehand == true
        current.checkWorkspace(request.expectedWorkspaceId, request.expectedWorkspaceMode, request.expectedRuntimeGeneration)
        checkCliSelectionIdentity(current.freehand, request.expectedFreehand, target, current.workspace?.mode)
        if (targetFreehand && (target != CliAgent.AGY || !current.localFreehand)) cliChanged()
        val settings = current.settings
        if (target != null && (current.hostId == null || CliAgent.find(settings, target) == null)) cliChanged()
        val action = cliSwitch(previous, target, targetFreehand, current.workspace?.id, request.newChat)
        if (previous != null) {
            if (action == CliSwitch.KEEP) return@post call.respond(mapOf("conversationId" to previous.id.toString()))
            chat.managementBusyReason(previous.id)?.let { throw ConversationBusyException(previous.id.toString(), listOf(it)) }
            if (action == CliSwitch.IN_PLACE) {
                try {
                    chat.setConversationCli(previous.id, target, expected = previous, freehand = targetFreehand,
                        expectedWorkspaceId = current.workspace?.id, expectedWorkspaceMode = current.workspace?.mode)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: MutationConflictException) {
                    cliChanged()
                } catch (_: IllegalStateException) {
                    cliChanged()
                }
                return@post call.respond(mapOf("conversationId" to previous.id.toString()))
            }
        }

        val result = CompletableDeferred<Uuid>()
        creating.putIfAbsent(request, result)?.let { pending ->
            return@post call.respond(mapOf("conversationId" to pending.await().toString()))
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
                    freehandWorkspaceId = current.workspace?.id.takeIf { targetFreehand },
                )
            })
            chat.prepareChat(id, preferredAssistantId = assistantId)
            val draft = chat.getConversationIfLoaded(id) ?: cliChanged()
            if (draft.assistantId != assistantId || draft.cliSession?.agentId != target || (draft.cliSession?.isFreehandAgy == true) != targetFreehand) cliChanged()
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
            if (current.freehand != latest.freehand || current.workspace?.mode != latest.workspace?.mode ||
                current.runtimeGeneration != latest.runtimeGeneration || current.hostId != latest.hostId || current.shared != latest.shared ||
                target != null && CliAgent.find(latest.settings, target) == null
            ) cliChanged()
            chat.materializeConversation(id, preferredAssistantId = assistantId)
            result.complete(id)
            call.respond(mapOf("conversationId" to id.toString()))
        } catch (failure: Throwable) {
            result.completeExceptionally(failure)
            throw failure
        } finally {
            creating.remove(request, result)
            chat.removeConversationReference(id)
        }
    }

    post("/{id}/cli/default") {
        val request = call.receive<JsonObject>().decodeConversationMutation(CliDefaultRequest.serializer())
        val id = call.parameters["id"].toUuid("conversation id")
        val assistantId = request.assistantId.toAssistantUuid()
        val current = source(assistantId, id)
        current.checkSelection(request.agentId, request.expectedRevision, request.expectedGeneration)
        val cli = current.conversation?.cliSession ?: cliChanged()
        current.checkWorkspace(request.expectedWorkspaceId, request.expectedWorkspaceMode, request.expectedRuntimeGeneration)
        checkCliSelectionIdentity(current.freehand, request.expectedFreehand, cli.agentId, current.workspace?.mode)
        if (request.expectedDefaultFreehand != null && current.defaultFreehand != request.expectedDefaultFreehand ||
            cli.isFreehandAgy && (!current.localFreehand || cli.freehandWorkspaceId != current.workspace?.id) ||
            request.enabled && current.hostId == null
        ) cliChanged()
        store.update { settings ->
            val assistant = settings.getAssistantById(assistantId) ?: cliChanged()
            if (!assistant.enabled || assistant.workspaceId != current.assistant.workspaceId ||
                assistant.defaultCliAgentId.orEmpty() != request.expectedDefaultAgentId ||
                assistant.defaultCliPermissionMode != current.assistant.defaultCliPermissionMode ||
                request.enabled && CliAgent.find(settings, cli.agentId) == null ||
                assistant.freehandAgyWorkspaceIds != current.assistant.freehandAgyWorkspaceIds ||
                assistant.disabledFreehandAgyWorkspaceIds != current.assistant.disabledFreehandAgyWorkspaceIds ||
                !request.enabled && (if (current.freehand) !current.defaultFreehand else assistant.defaultCliAgentId != cli.agentId)
            ) cliChanged()
            val updated = assistant.withCliDefault(cli, request.enabled, settings.defaultCliPermissionMode)
            settings.copy(assistants = settings.assistants.map { if (it.id == assistantId) updated else it })
        }
        call.respond(mapOf("status" to "ok"))
    }
}
