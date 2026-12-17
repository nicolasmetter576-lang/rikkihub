package me.rerere.rikkihub.data.ai.tools

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolConcurrency
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.ai.core.ToolProgressException
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.ai.mcp.McpManager
import me.rerere.rikkihub.data.ai.mcp.mcpAuthorization
import me.rerere.rikkihub.data.ai.prompts.promptTexts
import me.rerere.rikkihub.data.board.BoardAgyHost
import me.rerere.rikkihub.data.board.BoardWorker
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.board.withCollaborationContext
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.ContextMeter
import me.rerere.rikkihub.service.ContextPreview
import me.rerere.rikkihub.service.ContextSection
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.service.WorkTarget
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.data.board.CollaborationStatus
import me.rerere.rikkihub.data.book.BookStore
import me.rerere.rikkihub.data.book.history.BookHistory
import me.rerere.rikkihub.data.book.history.HistorySource
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AgySpecialistPreview
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliPermissionMode
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.SubagentState
import me.rerere.rikkihub.data.model.SubagentPolicy
import me.rerere.rikkihub.data.model.SubagentEdit
import me.rerere.rikkihub.data.model.allowsGenericSubagent
import me.rerere.rikkihub.data.model.genericDefaultsFor
import me.rerere.rikkihub.data.model.dispatchMode
import me.rerere.rikkihub.data.model.GenericSubagentDefaults
import me.rerere.rikkihub.data.model.legacySoloRestricted
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.MemoryRepository
import me.rerere.rikkihub.data.repository.SubagentPresetRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.repository.memoryId
import me.rerere.workspace.WorkspaceFilesScope
import java.security.MessageDigest
import kotlin.uuid.Uuid

internal const val GENERIC_EXPERT_ID = "00000000-0000-0000-0000-000000000000"

internal fun CompanionRoute.canIssueWorker(dispatch: Boolean, delegatedBy: String?): Boolean = when {
    legacyBoard || CreatorAssistantDefinition.isCreator(assistant.id) -> false
    delegatedBy == "subagent" || delegatedBy?.startsWith("expert:") == true -> config.allowRedispatch
    dispatch -> mode != CollaborationMode.SOLO && config.companionSubagents
    else -> mode != CollaborationMode.TRINE && conversation.allowsGenericSubagent(assistant)
}

internal fun CompanionRoute.canIssueSpecialists(dispatch: Boolean): Boolean =
    !legacyBoard && dispatchEnabled && if (dispatch) mode == CollaborationMode.TRINE else mode == CollaborationMode.SOLO

/** One directory is issued for one turn. The model selects only a key within that directory. */
internal class SpecialistRuntime(
    private val context: Context,
    private val settingsStore: SettingsStore,
    private val library: SubagentPresetRepository?,
    private val workspaces: WorkspaceRepository,
    private val memories: MemoryRepository,
    private val mcp: McpManager,
    private val bash: WorkspacePersistentBashSessionManager,
    private val books: BookStore?,
    private val agyHost: BoardAgyHost?,
    private val usageRecorder: UsageRecorder?,
    private val runner: WorkspaceSubagentRunner,
    private val boards: BoardRepository? = null,
    private val boardWorker: BoardWorker? = null,
    private val approvals: SpecialistApprovals,
) {
    private val collaborationStatus = CollaborationStatus(context)
    private val genericRole = WorkspaceSubagentPreset(
        id = GENERIC_EXPERT_ID,
        key = WorkspaceSubagentPresets.DEFAULT_AGENT,
        name = "General",
        description = "Complete a self-contained assignment with the supplied material and available tools.",
        systemPrompt = SPECIALIST_WORKER_PREAMBLE,
        modelSelection = SubagentPresetModelSelection.PARENT,
        acceptContext = false,
        capabilities = emptySet(),
    )

    class Directory(
        val tool: Tool?,
        val unavailable: Map<String, String>,
        private val identities: Map<String, String> = emptyMap(),
        val preview: List<AgySpecialistPreview> = emptyList(),
        val boardRoles: Set<String> = emptySet(),
        val names: List<String> = emptyList(),
        val codes: Map<String, String> = emptyMap(),
        private val selector: String = "agent",
        channelIdentities: Map<String, String> = identities,
    ) {
        val catalogueIdentity = catalogueHash(identities)
        val channelIdentity = if (channelIdentities == identities) catalogueIdentity else catalogueHash(channelIdentities)

        private fun catalogueHash(values: Map<String, String>) = MessageDigest.getInstance("SHA-256")
            .digest(values.toSortedMap().toString().toByteArray()).toHexString()

        fun identity(args: JsonElement): String? {
            val key = (args as? JsonObject)?.get(selector) as? JsonPrimitive ?: return null
            return if (key.isString) identities[key.content] else null
        }
    }

    private data class Scope(
        val workspace: WorkspaceEntity?,
        val filesScope: String?,
        val roles: List<WorkspaceSubagentPreset>,
        val target: String? = null,
    )

    private suspend fun scope(route: CompanionRoute): Scope {
        val id = route.assistant.workspaceId?.toString() ?: return Scope(null, null, emptyList())
        return try {
            val filesScope = if (route.conversation.workspaceCwdScoped) {
                WorkspaceFilesScope.normalize(route.conversation.workspaceCwd)
            } else null
            workspaces.runtimeGate.withSnapshot(id) {
                val row = workspaces.getById(id) ?: return@withSnapshot Scope(null, filesScope, emptyList())
                val remote = if (row.remoteEnabled) workspaces.remoteSubagentTarget(id) else null
                val target = if (row.remoteEnabled && remote == null) null else signature(
                    row.id, row.createdAt, row.root, row.mode, remote?.host, remote?.port, remote?.username,
                    remote?.remotePath, remote?.trustedFingerprint,
                )
                Scope(row, filesScope, WorkspaceSubagentPresets.tryParse(row.subagentPresets).orEmpty(), target)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A broken or unavailable mount must not prevent independent text work.
            Scope(null, null, emptyList())
        }
    }

    private data class Files(
        val projection: WorkspaceSubagentPreset? = null,
        val ids: Set<String> = emptySet(),
        val problem: Pair<String, String>? = null,
    )

    private fun Scope.files(route: CompanionRoute, role: WorkspaceSubagentPreset, local: Boolean = false): Files {
        fun unavailable(code: String, reason: String) =
            if (role.id in fileRoles || local) Files(problem = code to reason) else Files()

        if (SpecialistCapability.WORKSPACE_READ !in role.capabilities) {
            return unavailable("access", collaborationStatus.workspaceRead)
        }
        val row = workspace
        if (row == null || target == null || !row.filesReady) return unavailable("workspace", collaborationStatus.workspace)
        if (row.resolvedCodemodeMode == CodemodeMode.ONLY) return unavailable("codemode", collaborationStatus.codemode)
        val linked = if (local) role else roles.singleOrNull { it.libraryPresetId == role.id }
        if (!local && (roles.any { it.libraryPresetId == null && it.key == role.key } ||
                linked != null && !WorkspaceSubagentPresets.sameExecution(
                    role.copy(id = linked.id, libraryPresetId = role.id), linked,
                ))
        ) return Files(problem = "duplicate" to collaborationStatus.roleConflict)
        val includeBooks = filesScope == null && books != null
        val projection = linked?.takeIf { route.assistant.subagents.legacyWorkspaceId == row.id }
        val ids = if (projection == null) row.specialistTools(role, includeBooks)
            else row.controlledSubagentToolIds(projection, includeBooks)
        if (ids.isNullOrEmpty()) return unavailable("access", collaborationStatus.workspaceAccess)
        if (role.id in fileRoles && ids.none { it in specialistReadIds }) {
            return unavailable("access", collaborationStatus.workspaceRead)
        }
        return Files(projection, ids)
    }

    internal suspend fun subagentState(
        route: CompanionRoute,
        defaults: Boolean,
        edit: SubagentEdit? = null,
    ): Pair<SubagentState, SubagentPolicy> {
        val issued = scope(route)
        val owner = route.assistant
        val chat = route.conversation
        val current = if (defaults) owner.subagents else chat.subagents
        val row = issued.workspace
        val mode = chat.dispatchMode(owner)
        val legacy = owner.subagents.legacyWorkspaceId != null
        val revision = signature(defaults, route.identity, issued.target, row?.updatedAt, row?.toolApprovals)
        val state = SubagentState(
            revision, route.dispatchEnabled, current.specialistOverride(mode),
            chat.allowsGenericSubagent(owner), owner.subagents.genericToolEnabled, legacy,
            defaults = owner.subagents.genericDefaultsFor(row),
            specialistsEnabled = route.dispatchEnabled && (route.mode != CollaborationMode.SOLO || !chat.legacySoloRestricted(owner)),
        )
        if (edit == null) return state to current
        if (edit.revision != revision) throw MutationConflictException("Subagent permissions changed")
        val next = when (edit.action) {
            "defaults" -> {
                require(defaults)
                val nextDefaults = requireNotNull(edit.defaults)
                nextDefaults.modelId?.let { id ->
                    val model = requireNotNull(route.settings.findModelById(Uuid.parse(id)))
                    require(model.type == me.rerere.ai.provider.ModelType.CHAT &&
                        model.findProvider(route.settings.providers)?.enabled == true &&
                        model.findProvider(route.settings.providers, checkOverwrite = false)?.enabled == true)
                }
                current.copy(genericDefaults = nextDefaults, followWorkspaceDefaults = false)
            }
            "generic" -> {
                require(defaults)
                current.copy(genericToolEnabled = edit.value)
            }
            "enabled" -> current.copy(
                specialistOverrides = current.specialistOverrides + (mode to edit.value),
                legacySoloOptOut = current.legacySoloOptOut && mode != CollaborationMode.SOLO,
            )
            else -> throw IllegalArgumentException("Unknown subagent action")
        }
        return state to if (next == current) current else next.copy(revision = current.revision + 1)
    }

    private fun Scope.controlled(route: CompanionRoute, role: WorkspaceSubagentPreset, files: Files) =
        ControlledWorkspaceSubagent(
            checkNotNull(workspace), role, workspaces, route.conversation.workspaceCwd, filesScope,
            bash, books, settingsStore.settingsFlow.value.promptTexts(route.assistant), files.ids, files.projection,
        )

    private data class Entry(
        val source: WorkspaceSubagentPreset,
        val projection: WorkspaceSubagentPreset?,
        val controlled: ControlledWorkspaceSubagent?,
        val allowContext: Boolean,
        val model: Model?,
        val target: BoardAgyHost.Target?,
        val access: Map<SpecialistCapability, List<Tool>>,
        val ids: Set<String>,
        val identity: String,
    )

    private fun signature(vararg values: Any?): String {
        val material = values.joinToString("") { part -> part?.toString()?.let { "${it.length}:$it" } ?: "-" }
        return MessageDigest.getInstance("SHA-256").digest(material.toByteArray()).toHexString()
    }

    private val fileRoles = SpecialistPresets.all.filter { it.key in setOf("explorer", "developer", "reviewer", "tester") }
        .map { it.id }.toSet()

    suspend fun directory(
        route: CompanionRoute,
        parentModel: Model?,
        agyTarget: BoardAgyHost.Target?,
        dispatch: Boolean,
        executing: Boolean = false,
        delegatedBy: String? = null,
        boardDispatch: Tool? = null,
        onBoardCommitted: (suspend (BoardWorker.WorkerResult) -> Unit)? = null,
        currentBoardPath: suspend () -> List<String> = { route.path.map { it.id } },
        stillCurrent: suspend () -> Boolean,
    ): Directory {
        val assistant = route.assistant
        val cli = route.conversation.cliSession
        val nested = delegatedBy == "subagent" || delegatedBy?.startsWith("expert:") == true
        val wantsGeneric = (dispatch || nested || cli?.agentId == CliAgent.AGY) && route.canIssueWorker(dispatch, delegatedBy)
        val named = !nested && route.canIssueSpecialists(dispatch)
        val selection = if (named) route.config.enabledSpecialistIds else emptySet()
        if (!named && !wantsGeneric) return Directory(null, emptyMap())

        val unavailable = linkedMapOf<String, String>()
        val codes = mutableMapOf<String, String>()
        val issued = scope(route)
        val row = issued.workspace
        if (!dispatch && cli?.profileMode == AgyProfileMode.RAW_AGY) {
            return Directory(null, mapOf("agy" to collaborationStatus.raw), codes = mapOf("agy" to "raw"))
        }
        val genericDefaults = assistant.subagents.genericDefaultsFor(row)
        val legacy = assistant.subagents.legacyWorkspaceId
        val workspaceModel = row?.takeIf { it.id == legacy }?.subagentModelId
        val directWorkspace = !dispatch && !nested && row != null && legacy == row.id &&
            BuiltinToolIds.SUBAGENT in declaredWorkspaceToolIds(row)
        val issuers = linkedMapOf<String, Set<String>>()
        val genericAccess = when {
            nested -> {
                // A descendant can only use the intersection of every issuer's grants.
                val work = checkNotNull(currentCoroutineContext()[WorkRun])
                var parent = if (executing) work.task.parentId?.let { work.ledger.get(it) } else work.task
                var inherited = genericDefaults.capabilities
                while (parent != null && parent.role != "main") {
                    val role = parent.role
                    val policyRole = if (role == "subagent") "expert:$GENERIC_EXPERT_ID" else role
                    val disabled = ContextJournal.policy(route.conversation.id, policyRole).disabledTools
                    issuers[policyRole] = disabled
                    inherited = when (role) {
                        "subagent" -> inherited
                        "companion" -> inherited.intersect(route.specialist?.capabilities ?: setOf(SpecialistCapability.MEMORY_READ))
                        else -> {
                            val id = role.removePrefix("expert:")
                            val preset = (route.presets + issued.roles).firstOrNull { it.id == id && it.enabled }
                            // Legacy workspace presets execute only file tools. Their caller's memory and
                            // network capabilities were never issued to this worker.
                            val destination = if (parent.id == work.task.id) work.target
                                else JsonInstant.decodeFromString<WorkTarget>(parent.payload)
                            if (destination.tool == BuiltinToolIds.SUBAGENT) emptySet()
                            else inherited.intersect(preset?.capabilities.orEmpty())
                        }
                    }
                    parent = parent.parentId?.let { checkNotNull(work.ledger.get(it)) }
                }
                inherited
            }
            dispatch -> genericDefaults.capabilities.intersect(
                route.specialist?.capabilities ?: setOf(SpecialistCapability.MEMORY_READ),
            )
            directWorkspace && assistant.subagents.followWorkspaceDefaults ->
                genericDefaults.capabilities + SpecialistPresets.fullWorkspace
            else -> genericDefaults.capabilities
        }
        val inheritedRestrictions = issuers.values.flatten().mapTo(hashSetOf()) { it.removePrefix(AcpLocalBridge.NATIVE_PREFIX) }
        fun Map<SpecialistCapability, List<Tool>>.withinGrant() = if (inheritedRestrictions.isEmpty()) this
            else mapValues { (_, tools) -> tools.filterNot { it.name in inheritedRestrictions } }
        val textAgent = genericRole.copy(
            capabilities = genericAccess,
            modelSelection = if (genericDefaults.modelId == null) SubagentPresetModelSelection.PARENT
                else SubagentPresetModelSelection.FIXED,
            modelId = genericDefaults.modelId,
            acceptContext = genericDefaults.allowContext,
        )
        val oldApiDirectory = if (directWorkspace && cli == null) issued.roles.mapNotNull { it.libraryPresetId }.toSet() else emptySet()
        val selected = route.presets.filter {
            it.builtinKind == null && it.id !in oldApiDirectory && (selection?.contains(it.id) ?: it.enabled)
        }
        val locals = if (legacy != null && legacy == row?.id && (dispatch || cli != null || agyTarget != null)) issued.roles.filter {
            it.libraryPresetId == null && it.builtinKind == null && (selection?.contains(it.id) ?: it.enabled)
        } else emptyList()
        val boardKeys = mutableSetOf<String>()
        val entries = linkedMapOf<String, Entry>()
        val channelIdentities = linkedMapOf<String, String>()
        val settings = settingsStore.settingsFlow.value
        for (source in selected + locals + listOfNotNull(textAgent.takeIf { wantsGeneric })) {
            val key = source.key
            fun reject(code: String, reason: String): Nothing {
                codes[key] = code
                throw IllegalArgumentException(reason)
            }
            if (!source.enabled) {
                codes[key] = "disabled"
                unavailable[key] = collaborationStatus.roleDisabled
                continue
            }
            val local = locals.any { it === source }
            if (issued.roles.any { it.key == key && it.libraryPresetId == null } && !local) {
                codes[key] = "duplicate"
                unavailable[key] = collaborationStatus.roleConflict
                continue
            }
            if (local && selected.any { it.key == key }) continue
            try {
                val files = issued.files(route, source, local)
                val projection = files.projection
                val ids = files.ids
                files.problem?.let { (code, reason) -> reject(code, reason) }
                if (row == null && assistant.workspaceId != null &&
                    source.modelSelection == SubagentPresetModelSelection.WORKSPACE_DEFAULT &&
                    assistant.subagents.legacyWorkspaceId != null
                ) reject("workspace", collaborationStatus.workspace)
                val allowContext = source.acceptContext &&
                    (source === textAgent || assistant.workspaceId == null || row?.subagentAllowContext == true)
                val modelId = when (source.modelSelection) {
                    SubagentPresetModelSelection.PARENT -> null
                    SubagentPresetModelSelection.FIXED -> source.modelId
                    SubagentPresetModelSelection.WORKSPACE_DEFAULT -> workspaceModel
                }?.takeIf { it.isNotBlank() }
                val target = if (modelId == null && parentModel == null) agyTarget else null
                if (target != null) {
                    if (agyHost == null || target.agent.id != CliAgent.AGY) reject("agy", collaborationStatus.agyHost)
                    if (source.generationConfig != SubagentPresetGenerationConfig()) {
                        reject("parameters", collaborationStatus.agyParameters)
                    }
                }
                var access = externalTools(settings, assistant, source.capabilities, genericDefaults.takeIf { source === textAgent }).withinGrant()
                val canWorkOnBoard = SpecialistCapability.BOARD in source.capabilities && route.board?.locked == false &&
                    boardWorker != null && boards != null
                val model = if (target != null) null else {
                    val base = if (modelId == null) parentModel else settings.findModelById(Uuid.parse(modelId))
                    if (base == null) reject("model", collaborationStatus.modelMissing)
                    val resolved = availableSubagentPresetModel(
                        settings, base, workspaceModel, source, checkConfig = false, requiresTools = false,
                    ) ?: reject("model", collaborationStatus.roleModel)
                    if (source === textAgent && !isToolCapableChatModel(resolved)) access = emptyMap()
                    if ((canWorkOnBoard || ids.isNotEmpty() || access.values.any { it.isNotEmpty() }) && !isToolCapableChatModel(resolved)) {
                        reject("tools", collaborationStatus.roleTools)
                    }
                    presetModelConfigConflict(resolved, source)?.let { reason ->
                        reject("conflict", "${collaborationStatus.modelConflict} $reason")
                    }
                    resolved
                }
                val material = arrayOf(
                    local, WorkspaceSubagentPresets.executionFingerprint(listOfNotNull(source, projection)),
                    row?.id, row?.let { workspaceToolViewFingerprint(it, workspaces.runtimeGate.currentViewEpoch(it.id)) },
                    ids.sorted(), row?.let { ws -> (ids + BuiltinToolIds.SUBAGENT).sorted().map {
                        workspaces.runtimeGate.currentToolEpoch(ws.id, it)
                    } }, allowContext, model?.id, model?.modelId, model?.findProvider(settings.providers)?.id, target?.hostKey,
                    accessIdentity(settings, assistant, access), canWorkOnBoard,
                    ContextJournal.policy(route.conversation.id, "expert:${source.id}").copy(compressionHint = null),
                )
                if (canWorkOnBoard) boardKeys += key
                val controller = if (ids.isEmpty()) null else issued.controlled(route, source, files)
                val stable = signature(route.identity, *material)
                channelIdentities[key] = if (route.channelIdentity == route.identity) stable
                    else signature(route.channelIdentity, *material)
                entries[key] = Entry(source, projection, controller, allowContext, model, target, access, ids, stable)
            } catch (failure: IllegalArgumentException) {
                unavailable[key] = failure.message ?: collaborationStatus.directoryUnavailable
            } catch (_: IllegalStateException) {
                codes[key] = "changed"
                unavailable[key] = collaborationStatus.accessChanged
            }
        }
        val maintainer = route.maintainer?.takeIf { named && dispatch && boardDispatch != null && it.key !in entries }
        if (entries.isEmpty() && maintainer == null) return Directory(null, unavailable, codes = codes)
        val field = if (dispatch) "specialist" else "agent"
        suspend fun invoke(args: JsonElement, progress: ToolExecutionContext?): List<UIMessagePart> {
            val obj = args as? JsonObject
            val key = obj?.subagentString(field)
            if (maintainer != null && key == maintainer.key) {
                if (progress == null || !stillCurrent()) {
                    return failParts("unavailable", "The board task is no longer active.", maintainer.name, progress)
                }
                return checkNotNull(boardDispatch?.executeWithContext).invoke(args, progress)
            }
            val entry = key?.let(entries::get)
                ?: return failParts("unavailable", "Choose an enabled specialist from the current directory.", null, progress)
            val source = entry.source
            val request = JsonObject(obj - "wait" - "independent")
            val options = listOfNotNull(obj["wait"], obj["independent"])
            if (options.any { it != JsonPrimitive(true) && it != JsonPrimitive(false) }) {
                return failParts("error", "wait and independent must be boolean values.", source.name, progress)
            }
            val work = currentCoroutineContext()[WorkRun]
            val independent = obj["independent"] == JsonPrimitive(true) || work?.task?.independent == true
            if (independent && "resume_run_id" in request) {
                return failParts("error", "Independent reviews cannot reuse a previous run.", source.name, progress)
            }
            if (!entry.allowContext && request.keys.any { it in setOf("context", "excerpts", "summary") }) {
                return failParts("error", "Context is disabled for this specialist.", source.name, progress)
            }
            suspend fun requireCurrent() {
                currentCoroutineContext().ensureActive()
                check(stillCurrent())
                check(issuers.all { (issuer, disabled) ->
                    ContextJournal.policy(route.conversation.id, issuer).disabledTools == disabled
                })
                val latest = settingsStore.settingsFlow.value
                val actor = checkNotNull(latest.getAssistantById(assistant.id))
                check(actor.workspaceId == assistant.workspaceId && actor.enabled && actor.subagents == assistant.subagents)
                if (source !== textAgent && (entry.projection == null || entry.projection.libraryPresetId != null)) {
                    val live = library?.list()?.presets?.singleOrNull { it.id == source.id }
                    check(live != null && live.executionRevision == source.executionRevision &&
                        WorkspaceSubagentPresets.sameExecution(source, live))
                }
                entry.model?.let { model ->
                    check(latest.findModelById(model.id) == model)
                    check(model.findProvider(latest.providers)?.enabled == true &&
                        model.findProvider(latest.providers, checkOverwrite = false)?.enabled == true &&
                        model.findProvider(latest.providers) == model.findProvider(settings.providers))
                }
                val freshAccess = if (source === textAgent && entry.model?.let(::isToolCapableChatModel) == false) {
                    emptyMap()
                } else externalTools(latest, actor, source.capabilities, genericDefaults.takeIf { source === textAgent }).withinGrant()
                check(accessIdentity(latest, actor, freshAccess) == accessIdentity(settings, assistant, entry.access))
                if (row != null && (entry.controlled != null || entry.allowContext || source === textAgent ||
                        source.modelSelection == SubagentPresetModelSelection.WORKSPACE_DEFAULT && row.subagentModelId != null)
                ) {
                    val live = checkNotNull(workspaces.getById(row.id))
                    check(live.subagentModelId == row.subagentModelId && live.subagentAllowContext == row.subagentAllowContext)
                    if (source === textAgent) check(actor.subagents.genericDefaultsFor(live) == genericDefaults)
                    entry.projection?.let {
                        check(live.controlledSubagentToolIds(it, issued.filesScope == null && books != null) == entry.ids)
                    }
                }
            }
            return try {
                requireCurrent()
                if (!executing && work != null) {
                    return work.dispatch(
                        role = source.workerRole(),
                        label = source.name,
                        tool = if (dispatch) BuiltinToolIds.DISPATCH_SPECIALIST else BuiltinToolIds.INVOKE_SPECIALIST,
                        args = request, context = progress, identity = entry.identity,
                        wait = obj["wait"] != JsonPrimitive(false), independent = independent,
                        backend = entry.model?.modelId ?: "AGY ${entry.target?.cli?.modelId.orEmpty()}",
                        model = entry.model?.id?.toString(),
                    )
                }
                if (work == null && (independent || obj["wait"] == JsonPrimitive(false))) {
                    return failParts("unavailable", "This session cannot accept a managed task.", source.name, progress)
                }
                if (source === textAgent && genericDefaults.requireApproval &&
                    (work == null || !work.resuming || work.ledger.history(work.task) == null)
                ) {
                    val label = entry.model?.let { it.displayName.ifBlank { it.modelId } }
                        ?: entry.target?.cli?.modelId ?: "Antigravity"
                    val summary = listOfNotNull(
                        request.subagentString("prompt") ?: request.subagentString("task"),
                        request.subagentString("context"), request.subagentString("summary"), request.subagentString("excerpts"),
                    ).joinToString("\n\n")
                    val approved = approvals.ask(route.key, label, false, "dispatch", "", null, summary)
                    if (!approved) return failParts("unavailable", "Dispatch was not approved.", source.name, progress)
                    requireCurrent()
                }
                execute(
                    route, issued, entry, request, dispatch, progress, ::requireCurrent,
                    onBoardCommitted, currentBoardPath,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: ToolProgressException) {
                throw e
            } catch (failure: Exception) {
                if (work != null) throw failure
                failParts("unavailable", "The specialist or its permissions changed. Refresh the directory and retry.", source.name, progress)
            }
        }

        val identities = entries.mapValuesTo(linkedMapOf()) { it.value.identity }
        if (maintainer != null) {
            identities[maintainer.key] = signature(route.identity, maintainer.id, maintainer.executionRevision)
            channelIdentities[maintainer.key] = signature(route.channelIdentity, maintainer.id, maintainer.executionRevision)
        }
        fun Entry.toolNames() = ids.sorted() + access.values.flatten().map { it.name } +
            if (source.key in boardKeys) listOf("board_*") else emptyList()
        val tool = Tool(
            name = if (dispatch) BuiltinToolIds.DISPATCH_SPECIALIST else BuiltinToolIds.INVOKE_SPECIALIST,
            description = buildString {
                entries.values.forEach { entry ->
                    val role = entry.source
                    val tools = entry.toolNames()
                    appendLine("${role.key} — ${role.name}. ${role.description} " +
                        "Tools: ${tools.joinToString().ifBlank { "none (text only)" }}. Context: ${entry.allowContext}.")
                }
                if (maintainer != null) {
                    appendLine("${maintainer.key} — ${maintainer.name}. ${maintainer.description} Tools: board_*. Context: true.")
                }
            },
            parameters = { parameters(dispatch, identities.keys, maintainer != null || entries.values.any { it.allowContext }) },
            execute = { invoke(it, null) },
            executeWithContext = ::invoke,
        ).withBuiltinConcurrency(settings.toolExecution)
            .applyBuiltinOverride(settings.toolOverrides, texts = settings.promptTexts(assistant))
        val preview = if (dispatch) emptyList() else entries.values.map { entry ->
            val role = entry.source
            AgySpecialistPreview(
                key = role.key, name = role.name, description = role.description,
                model = entry.model?.let { it.displayName.ifBlank { it.modelId } }
                    ?: entry.target?.cli?.modelId?.let { "Antigravity · $it" } ?: "Antigravity",
                tools = entry.toolNames(),
                acceptsContext = entry.allowContext,
                viewOnlyEditor = BuiltinToolIds.STR_REPLACE_EDITOR in entry.ids &&
                    SpecialistCapability.WORKSPACE_WRITE !in role.capabilities,
            )
        }
        return Directory(tool, unavailable, identities, preview, boardKeys, entries.values.map { it.source.name }, codes, field, channelIdentities)
    }

    private fun parameters(dispatch: Boolean, keys: Set<String>, context: Boolean): InputSchema.Obj {
        val selector = if (dispatch) "specialist" else "agent"
        val assignment = if (dispatch) "task" else "prompt"
        fun string(hint: String) = buildJsonObject {
            put("type", "string")
            put("description", hint)
            put("maxLength", SUBAGENT_MAX_FIELD_CHARS)
        }
        return InputSchema.Obj(
            properties = buildJsonObject {
                addDispatchOptions()
                put(selector, buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { keys.forEach { add(it) } })
                })
                put(assignment, string("A self-contained assignment with a clear deliverable."))
                if (dispatch) {
                    if (context) {
                        put("excerpts", string("Relevant verbatim excerpts, only if the chosen specialist accepts context."))
                        put("summary", string("Brief context, only if the chosen specialist accepts context."))
                    }
                    put("resume_run_id", string("Optional run_id of a completed turn of this specialist in this conversation."))
                } else {
                    put("description", string("Optional short title for this task."))
                    if (context) put("context", string("Optional excerpts for a specialist that accepts context."))
                }
            },
            required = listOf(selector, assignment),
        )
    }

    private suspend fun execute(
        route: CompanionRoute,
        scope: Scope,
        entry: Entry,
        input: JsonObject,
        dispatch: Boolean,
        progress: ToolExecutionContext?,
        requireCurrent: suspend () -> Unit,
        onBoardCommitted: (suspend (BoardWorker.WorkerResult) -> Unit)?,
        currentBoardPath: suspend () -> List<String>,
    ): List<UIMessagePart> {
        val source = entry.source
        val work = currentCoroutineContext()[WorkRun]
        val independent = work?.task?.independent == true
        val fields = if (dispatch) setOf("task", "specialist", "excerpts", "summary", "resume_run_id")
            else setOf("prompt", "agent", "context", "description")
        if (input.any { (key, value) ->
                key !in fields || value !is JsonPrimitive || !value.isString || value.content.length > SUBAGENT_MAX_FIELD_CHARS
            } || !entry.allowContext && input.keys.any { it in setOf("context", "summary", "excerpts") }
        ) return failParts("error", "Invalid fields or context is disabled for this specialist.", source.name, progress)
        val args = if (!dispatch) input else buildJsonObject {
            put("agent", source.key)
            put("prompt", input.subagentString("task").orEmpty())
            val context = listOfNotNull(
                input.subagentString("summary")?.let { "Background:\n$it" },
                input.subagentString("excerpts")?.let { "Quoted material:\n$it" },
            ).joinToString("\n\n")
            if (context.isNotEmpty()) put("context", context)
        }
        val request = when (val parsed = parseSubagentArgs(args, entry.allowContext)) {
            is SubagentParseResult.Fail -> return failParts(parsed.status, parsed.message, source.name, progress)
            is SubagentParseResult.Ok -> parsed.args
        }

        suspend fun start(snapshot: (suspend () -> WorkspaceToolSnapshot)?): List<UIMessagePart> {
            requireCurrent()
            suspend fun currentTools() = snapshot?.invoke()?.let {
                if (independent) it.forSubagent(source, allowWrites = false) else it
            }
            val initial = currentTools()?.tools.orEmpty()
            if (initial.mapNotNull { it.workspaceIdentity?.stableId }.any { it !in entry.ids }) {
                return failParts("unavailable", "Workspace tools changed. Retry with the current directory.", source.name, progress)
            }
            val workspaceIds = initial.mapNotNullTo(mutableSetOf()) { it.workspaceIdentity?.stableId }
            val runId = Uuid.random().toString()
            val bound = route.board
            val board = if (!independent && SpecialistCapability.BOARD in source.capabilities &&
                route.mode != CollaborationMode.FUSION && bound?.locked == false && boardWorker != null && boards != null
            ) {
                val owner = currentCoroutineContext().job
                val path = route.path.map { it.id }
                val baseRevisionId = boards.resolve(bound.id, route.key, path)?.id
                boardWorker.prepareFusion(BoardWorker.Job(
                    runId = runId,
                    conversationId = route.key,
                    assistantId = route.assistant.id,
                    boardId = bound.id,
                    pathMessageIds = path,
                    baseRevisionId = baseRevisionId,
                    task = "",
                    withdrawn = { !owner.isActive },
                    mode = route.mode,
                    ordinarySpecialist = true,
                    stillCurrent = {
                        try {
                            requireCurrent()
                            // An appended message can carry a newer board revision on the same branch.
                            val latest = currentBoardPath()
                            latest.take(path.size) == path &&
                                boards.resolve(bound.id, route.key, latest)?.id == baseRevisionId
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            false
                        }
                    },
                ))
            } else null
            val access = if (independent) entry.access.forIndependentReview() else entry.access
            val effective = buildSet {
                addAll(access.filterValues { it.isNotEmpty() }.keys)
                if (board != null) add(SpecialistCapability.BOARD)
                if (workspaceIds.any { it in specialistReadIds }) add(SpecialistCapability.WORKSPACE_READ)
                if (workspaceIds.any { it !in specialistReadIds } || !independent && BuiltinToolIds.STR_REPLACE_EDITOR in workspaceIds &&
                    SpecialistCapability.WORKSPACE_WRITE in source.capabilities &&
                    (scope.workspace?.bookMode != true || BookHistory.currentSource() is HistorySource.Ai)
                ) add(SpecialistCapability.WORKSPACE_WRITE)
                if (workspaceIds.any { it == BuiltinToolIds.WORKSPACE_SHELL || it == BuiltinToolIds.BASH }) {
                    add(SpecialistCapability.WORKSPACE_SHELL)
                }
            }
            val run = SpecialistRun(
                context, route, signature(entry.identity, effective.sorted(), workspaceIds.sorted()),
                effective, input.subagentString("resume_run_id"), requireCurrent, runId, board, onBoardCommitted,
            )
            suspend fun invoke(): List<UIMessagePart> = withContext(run) {
                val role = "expert:${source.id}"
                val policy = ContextJournal.policy(route.conversation.id, role)
                if (!run.loadHistory(policy)) return@withContext failParts(
                    "unavailable", "That run cannot be resumed in this branch or with the current permissions. Start a new task.",
                    source.name, progress,
                )
                val extra = gateMemory(access, route, source, entry.target != null, requireCurrent)
                    .mapValues { (_, tools) -> tools.map(run::authorized) }
                val collaboration = if (work == null || entry.model?.let(::isToolCapableChatModel) == false) emptyList() else {
                    val worker = if (!work.config.allowRedispatch) null else directory(
                        route, entry.model, entry.target, dispatch = false, delegatedBy = work.task.role,
                        stillCurrent = { requireCurrent(); true },
                    ).tool
                    (work.communicationTools(route.settings, route.assistant) + listOfNotNull(worker)).map(run::authorized)
                }
                if (entry.target != null) {
                    val tools = initial.map(run::authorized) + extra.values.flatten() + run.boardTools + collaboration
                    check(tools.map { it.name }.distinct().size == tools.size)
                    withCollaborationContext(route.conversation.id, role, route.path.map { it.id }, true) {
                        runAgySpecialist(
                            context, checkNotNull(agyHost), usageRecorder, route, entry.target, source,
                            request, run, tools.filterNot { it.name in policy.disabledTools }, progress, policy,
                        )
                    }
                } else {
                    runner.run(
                        parentConversationId = route.conversation.id,
                        parentAssistant = if (snapshot == null) route.assistant.copy(workspaceId = null) else route.assistant,
                        parentModel = checkNotNull(entry.model),
                        cwd = route.conversation.workspaceCwd.takeIf { snapshot != null },
                        harnessMinimal = snapshot != null && scope.workspace?.harnessMinimal == true,
                        allowContext = entry.allowContext,
                        subagentModelId = if (source.key == WorkspaceSubagentPresets.DEFAULT_AGENT) source.modelId
                            else scope.workspace?.takeIf { it.id == route.assistant.subagents.legacyWorkspaceId }?.subagentModelId,
                        args = args,
                        childTools = emptyList(),
                        toolContext = progress,
                        childToolSnapshotProvider = snapshot?.let {
                            {
                                requireCurrent()
                                val current = checkNotNull(currentTools())
                                check(current.tools.map { it.workspaceIdentity?.stableId }.toSet() == workspaceIds)
                                current.copy(tools = current.tools.map(run::authorized))
                            }
                        },
                        preset = source.takeUnless { it.key == WorkspaceSubagentPresets.DEFAULT_AGENT },
                        texts = settingsStore.settingsFlow.value.promptTexts(route.assistant),
                        additionalTools = { extra },
                        genericCapabilities = source.capabilities,
                        workerTools = { collaboration },
                    )
                }
            }
            return try {
                invoke()
            } finally {
                if (board != null) withContext(NonCancellable) { board.discard() }
            }
        }
        return if (entry.controlled != null) entry.controlled.run { start(it) }
            else start(null)
    }

    private fun accessIdentity(
        settings: Settings,
        assistant: Assistant,
        access: Map<SpecialistCapability, List<Tool>>,
    ): String {
        val names = access.values.flatten().map { it.name }.sorted()
        val web = names.any { it == BuiltinToolIds.SEARCH_WEB || it == BuiltinToolIds.SCRAPE_WEB }
        val servers = settings.mcpServers.filter { server ->
            server.id in assistant.mcpServers && names.any { it.startsWith("mcp__${server.commonOptions.name}__") }
        }.sortedBy { it.id.toString() }
        return signature(
            names, assistant.memoryId.takeIf { names.any { it in MemoryToolNames.ALL } },
            servers.map { server -> settings.mcpAuthorization(server.id, assistant.id) },
            servers.map { server -> server.id to server.commonOptions.tools.filter {
                "mcp__${server.commonOptions.name}__${it.name}" in names
            } },
            if (web) settings.searchServiceSelected else null,
        )
    }

    private fun gateMemory(
        access: Map<SpecialistCapability, List<Tool>>,
        route: CompanionRoute,
        role: WorkspaceSubagentPreset?,
        agy: Boolean,
        requireCurrent: suspend () -> Unit,
    ): Map<SpecialistCapability, List<Tool>> {
        if (SpecialistCapability.MEMORY_WRITE !in access) return access
        val cli = route.conversation.cliSession
        if ((!agy && cli?.agentId != CliAgent.AGY) || cli?.permissionMode == CliPermissionMode.AUTO) return access
        val name = checkNotNull(role).name
        val assistant = route.assistant
        val writes = buildMemoryTools(memories, assistant.memoryId, SpecialistCapability.MEMORY_READ in access) { operation ->
            { path, before, after ->
                requireCurrent()
                val approved = approvals.ask(route.key, name, assistant.useGlobalMemory, operation, path, before, after)
                requireCurrent()
                approved
            }
        }.filter { it.name in MemoryToolNames.WRITES }
        return access + (SpecialistCapability.MEMORY_WRITE to writes)
    }

    internal fun externalTools(
        settings: Settings,
        assistant: Assistant,
        allowed: Set<SpecialistCapability>,
        generic: GenericSubagentDefaults? = null,
    ): Map<SpecialistCapability, List<Tool>> = buildMap {
        if (assistant.enableMemory) {
            val tools = buildMemoryTools(memories, assistant.memoryId, allowConflictRead = SpecialistCapability.MEMORY_READ in allowed)
            if (SpecialistCapability.MEMORY_READ in allowed) {
                put(SpecialistCapability.MEMORY_READ, tools.filter { it.name in setOf(MemoryToolNames.READ, MemoryToolNames.LIST) })
            }
            if (SpecialistCapability.MEMORY_WRITE in allowed) {
                put(SpecialistCapability.MEMORY_WRITE, tools.filter { it.name in MemoryToolNames.WRITES })
            }
        }
        if (SpecialistCapability.WEB_AND_EXTERNAL in allowed) {
            val tools = buildList {
                if (assistant.enableWebSearch) addAll(createSearchTools(settings).filter {
                    when (it.name) {
                        BuiltinToolIds.SEARCH_WEB -> generic?.webSearch != false
                        BuiltinToolIds.SCRAPE_WEB -> generic?.webRead != false
                        else -> false
                    }
                })
                if (generic?.externalRead == false) return@buildList
                val available = mcp.getLiveTools(assistant).groupBy { "mcp__${it.serverName}__${it.tool.name}" }
                for ((wire, entries) in available) {
                    val issued = entries.singleOrNull() ?: continue
                    val (id, serverName, tool) = issued
                    if (tool.readOnlyHint != true || tool.needsApproval || !serverName.matches(Regex("[A-Za-z0-9]+")) ||
                        !wire.matches(Regex("[A-Za-z0-9_-]{1,64}"))
                    ) continue
                    val server = settings.mcpServers.singleOrNull { it.id == id } ?: continue
                    add(Tool(
                        name = wire,
                        description = tool.description.orEmpty(),
                        parameters = { tool.inputSchema },
                        execute = { args ->
                            val live = mcp.findLiveToolPolicy(id, tool.name, assistant.id)
                            check(live == issued && settingsStore.settingsFlow.value.mcpServers.singleOrNull { it.id == id } == server)
                            if (currentCoroutineContext()[AcpLocalBridge.McpCall] != null) {
                                mcp.callBridgedTool(assistant.id, issued, args.jsonObject)
                            } else mcp.callTool(assistant.id, issued, args.jsonObject)
                        },
                        concurrency = if (tool.isParallel) ToolConcurrency.Parallel else ToolConcurrency.Exclusive,
                    ))
                }
            }
            put(SpecialistCapability.WEB_AND_EXTERNAL, tools)
        }
    }

    suspend fun inspectExpert(
        route: CompanionRoute,
        role: String,
        parentModel: Model?,
        history: List<ContextSection>,
        draft: BoardWorker.FusionDraft?,
    ): ContextPreview {
        val id = role.removePrefix("expert:")
        val scope = scope(route)
        val defaults = route.assistant.subagents.genericDefaultsFor(scope.workspace)
        val generic = id == GENERIC_EXPERT_ID
        val preset = if (generic) genericRole.copy(
            capabilities = defaults.capabilities, modelId = defaults.modelId,
            modelSelection = if (defaults.modelId == null) SubagentPresetModelSelection.PARENT else SubagentPresetModelSelection.FIXED,
        ) else route.presets.firstOrNull { it.id == id }
            ?: scope.roles.firstOrNull { it.id == id && it.libraryPresetId == null }
            ?: error(collaborationStatus.roleMissing)
        val policy = ContextJournal.policy(route.conversation.id, role)
        val fixed = when (preset.modelSelection) {
            SubagentPresetModelSelection.FIXED -> preset.modelId
            SubagentPresetModelSelection.PARENT -> null
            SubagentPresetModelSelection.WORKSPACE_DEFAULT -> scope.workspace
                ?.takeIf { it.id == route.assistant.subagents.legacyWorkspaceId }?.subagentModelId
        }
        val model = if (fixed == null) parentModel else route.settings.findModelById(Uuid.parseOrNull(fixed))
        val agy = fixed == null && model == null && route.conversation.cliSession?.agentId == CliAgent.AGY
        val files = scope.files(route, preset, local = scope.roles.any { it === preset })
        val workspace = files.ids.sorted()
        val external = externalTools(route.settings, route.assistant, preset.capabilities, defaults.takeIf { generic })
        val contact = if (agy || model?.let(::isToolCapableChatModel) == true) {
            WorkRun.communication(route.config, role, child = true, overrides = route.settings.toolOverrides,
                texts = route.settings.promptTexts(route.assistant)).singleOrNull()
        } else null
        val tools = (workspace + external.values.flatten().map { it.name } + draft?.tools.orEmpty().map { it.name } +
            listOfNotNull(contact?.name)).distinct()
        val preamble = if (workspace.isEmpty()) SPECIALIST_WORKER_PREAMBLE else SUBAGENT_WORKER_PREAMBLE
        val system = buildString {
            append(preamble)
            draft?.let {
                val guide = if (agy) it.instructions.replace("board_", "${AcpLocalBridge.NATIVE_PREFIX}board_") else it.instructions
                append("\n\n").append(guide)
            }
            if (!generic || agy) append("\n\n").append(preset.systemPrompt)
        }
        val sections = buildList {
            add(ContextSection("prompt", preset.name, policy.instructions(system), preset.key))
            if (policy.variables.isNotEmpty()) add(ContextSection("variables", "变量", policy.variables.toString(), preset.key))
            for (part in preset.promptSections) {
                add(ContextSection("template", part.title, part.content, preset.key, omitted = if (part.enabled) null else "disabled"))
            }
            for (name in tools) {
                val content = if (contact != null && name == contact.name) {
                    val schema = contact.parameters()?.let { JsonInstant.encodeToString(InputSchema.serializer(), it) }
                    listOfNotNull(contact.description, schema).joinToString("\n")
                } else name
                add(ContextSection("tools", name, content, preset.key, omitted = if (name in policy.disabledTools) "disabled" else null))
            }
            for (item in history) {
                add(item.copy(omitted = if (item.messageId in policy.excluded) "excluded" else "resume_run_id"))
            }
            files.problem?.let { add(ContextSection("error", preset.name, it.second, preset.key)) }
        }
        return ContextPreview(
            role, ContextMeter(model = model?.modelId ?: route.conversation.cliSession?.modelId.orEmpty(), window = model?.contextLength),
            policy, sections, tools, cli = agy,
        )
    }

    suspend fun previewFusion(route: CompanionRoute, onBlocked: (String, String) -> Unit): List<String> {
        val role = checkNotNull(route.specialist)
        val files = scope(route).files(route, role)
        files.problem?.let { (code, reason) ->
            onBlocked(code, reason)
            return emptyList()
        }
        val access = externalTools(settingsStore.settingsFlow.value, route.assistant, role.capabilities)
        return buildList {
            if (route.board?.locked == false) add("board_*")
            addAll(access.values.flatten().map { it.name })
            addAll(files.ids.sorted())
        }
    }

    suspend fun <T> withCompanionTools(
        route: CompanionRoute,
        stillCurrent: suspend () -> Boolean,
        block: suspend (List<Tool>) -> T,
    ): T {
        if (route.legacyBoard || route.mode == CollaborationMode.SOLO ||
            CreatorAssistantDefinition.isCreator(route.assistant.id)
        ) return block(emptyList())
        val settings = settingsStore.settingsFlow.value
        val role = route.specialist
        val allowed = if (route.mode == CollaborationMode.TRINE) setOf(SpecialistCapability.MEMORY_READ)
            else checkNotNull(role).capabilities
        val agy = route.usesAgy
        val access = externalTools(settings, route.assistant, allowed)
        val issued = scope(route)
        val row = issued.workspace

        suspend fun requireCurrent() {
            currentCoroutineContext().ensureActive()
            check(stillCurrent()) { collaborationStatus.accessChanged }
            val latest = settingsStore.settingsFlow.value
            val actor = checkNotNull(latest.getAssistantById(route.assistant.id))
            check(actor.enabled && actor.workspaceId == route.assistant.workspaceId &&
                actor.subagents == route.assistant.subagents)
            if (role != null) {
                val fresh = library?.list()?.presets?.singleOrNull { it.id == role.id }
                check(fresh != null && fresh.executionRevision == role.executionRevision &&
                    WorkspaceSubagentPresets.sameExecution(fresh, role))
            }
            check(accessIdentity(latest, actor, externalTools(latest, actor, allowed)) ==
                accessIdentity(settings, route.assistant, access))
        }

        suspend fun offer(workspaceTools: List<Tool>): T {
            requireCurrent()
            val gated = gateMemory(access, route, role, agy, ::requireCurrent)
            val combined = workspaceTools + gated.values.flatten()
            check(combined.map { it.name }.distinct().size == combined.size) { collaborationStatus.toolNames }
            return block(combined.map { it.authorized(::requireCurrent) })
        }
        if (role != null) {
            val files = issued.files(route, role)
            files.problem?.let { error(it.second) }
            if (files.ids.isEmpty()) return offer(emptyList())
            return issued.controlled(route, role, files).run { snapshot -> offer(snapshot().tools) }
        }
        if (row == null) return offer(emptyList())
        val ids = row.specialistTools(null, issued.filesScope == null && books != null).orEmpty()
        if (ids.isEmpty()) return offer(emptyList())
        return withWorkspaceSubagentTools(
            row.id, workspaces, route.conversation.workspaceCwd, issued.filesScope,
            null, books, WorkspaceGateToolRunner(workspaces.runtimeGate), settings.promptTexts(route.assistant), null,
            loadWorkspace = {
                val live = checkNotNull(workspaces.getById(row.id))
                check(live.specialistTools(null, issued.filesScope == null && books != null) == ids)
                live
            },
            allowedStableIds = ids,
        ) { snapshot ->
            offer(snapshot().forSubagent(null, ids, allowWrites = false).tools)
        }
    }
}
