package me.rerere.rikkihub.data.ai.tools

import me.rerere.rikkihub.data.datastore.acceptsSavedSelection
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
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.ai.mcp.McpManager
import me.rerere.rikkihub.data.ai.mcp.LiveMcpToolPolicy
import me.rerere.rikkihub.data.ai.mcp.McpTool
import me.rerere.rikkihub.data.ai.mcp.McpStatus
import me.rerere.rikkihub.data.ai.mcp.byWireName
import me.rerere.rikkihub.data.ai.mcp.offeredMcpTools
import me.rerere.rikkihub.data.ai.prompts.promptTexts
import me.rerere.rikkihub.data.board.BoardAgyHost
import me.rerere.rikkihub.data.board.BoardWorker
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.board.withCollaborationContext
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.ContextMeter
import me.rerere.rikkihub.service.ContextPreview
import me.rerere.rikkihub.service.ContextSection
import me.rerere.rikkihub.service.ContextSegment
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.service.buildRequestPromptParts
import me.rerere.rikkihub.service.splitWorkspacePromptSegments
import me.rerere.rikkihub.service.withSanitizedOrigins
import me.rerere.rikkihub.data.freehand.withFreehandWorker
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.data.board.CollaborationStatus
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.AgyGuardConfigStore
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AgySpecialistPreview
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliPermissionMode
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.SubagentState
import me.rerere.rikkihub.data.model.SubagentPolicy
import me.rerere.rikkihub.data.model.SubagentEdit
import me.rerere.rikkihub.data.model.allowsGenericSubagent
import me.rerere.rikkihub.data.model.effectiveAssistant
import me.rerere.rikkihub.data.model.effectivePrimaryWorkspaceId
import me.rerere.rikkihub.data.model.effectiveWorkspaceBindingId
import me.rerere.rikkihub.data.model.effectiveWorkspaceIds
import me.rerere.rikkihub.data.model.genericSubagentPreference
import me.rerere.rikkihub.data.model.newChatGenericSubagentEnabled
import me.rerere.rikkihub.data.model.genericDefaultsFor
import me.rerere.rikkihub.data.model.dispatchMode
import me.rerere.rikkihub.data.model.GenericSubagentDefaults
import me.rerere.rikkihub.data.model.withWorkspaceIds
import me.rerere.rikkihub.data.model.workerSources
import me.rerere.rikkihub.data.model.workspaceIds
import me.rerere.rikkihub.R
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

internal fun McpTool.accessSummary(context: Context): String = listOf(
    context.getString(when (readOnlyHint) {
        true -> R.string.external_declared_read_only
        false -> R.string.external_may_modify
        null -> R.string.external_undeclared
    }),
    context.getString(if (needsApproval) R.string.external_asks else R.string.external_without_prompt),
).joinToString(" · ")

internal fun LiveMcpToolPolicy.accessLabel(context: Context) =
    "$serverName · ${serverId.toString().take(8)} · ${tool.name} · ${tool.accessSummary(context)}"

internal fun Model.providerToolPreview(context: Context): ContextSection? {
    if (tools.isEmpty()) return null
    val title = displayName.ifBlank { modelId } + " · " + context.getString(R.string.setting_page_built_in_tools)
    val names = tools.map {
        context.getString(when (it) {
            BuiltInTools.Search -> R.string.search_picker_model_title
            BuiltInTools.UrlContext -> R.string.setting_page_built_in_tools_url_context
            BuiltInTools.ImageGeneration -> R.string.setting_page_built_in_tools_image_generation
        })
    }
    return ContextSection("status", title, names.joinToString(" · "), modelId)
}

internal fun CompanionRoute.canIssueWorker(dispatch: Boolean, delegatedBy: String?): Boolean = when {
    legacyBoard -> false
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
        val roleTools: Map<String, List<String>> = emptyMap(),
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
        val id = route.conversation.effectivePrimaryWorkspaceId(route.settings)?.toString()
            ?: return Scope(null, null, emptyList())
        return try {
            val filesScope = if (route.conversation.workspaceCwdScoped) {
                WorkspaceFilesScope.normalize(route.conversation.workspaceCwd)
            } else null
            workspaces.runtimeGate.withSnapshot(id) {
                val row = workspaces.getById(id) ?: return@withSnapshot Scope(null, filesScope, emptyList())
                val remote = if (row.remoteEnabled) workspaces.remoteSubagentTarget(id) else null
                val unavailable = row.mode == WorkspaceMode.FREEHAND && (!row.isFreehandCommandEnabled() ||
                    !workspaces.freehandCommandAvailable(row, route.conversation.workspaceCwd, filesScope))
                val target = if (unavailable || row.remoteEnabled && remote == null) null else signature(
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
        val row = workspace
        if (row == null || target == null || !row.filesReady) return Files()
        if (row.mode == WorkspaceMode.FREEHAND && row.remoteEnabled && filesScope != null) return Files()
        val linked = if (local) role else roles.singleOrNull { it.libraryPresetId == role.id }
        if (!local && (roles.any { it.libraryPresetId == null && it.key == role.key } ||
                linked != null && !WorkspaceSubagentPresets.sameExecution(
                    role.copy(id = linked.id, libraryPresetId = role.id), linked,
                ))
        ) return Files(problem = "duplicate" to collaborationStatus.roleConflict)
        val projection = linked?.takeIf { local || route.assistant.subagents.legacyWorkspaceId == row.id }
        val ids = if (projection == null) row.specialistTools(role)
            else row.controlledSubagentToolIds(projection)
        return Files(projection, ids.orEmpty())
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
        val sources = if (defaults) externalSources(route, issued) else emptyList()
        val revision = signature(defaults, route.identity, issued.target, row?.updatedAt, row?.toolApprovals, sources,
            owner.defaultGenericSubagentEnabled.takeIf { defaults })
        val state = SubagentState(
            revision, route.dispatchEnabled, current.specialistOverride(mode),
            if (defaults) owner.newChatGenericSubagentEnabled() else chat.genericSubagentPreference(owner),
            if (defaults) owner.defaultGenericSubagentEnabled ?: owner.subagents.genericToolEnabled else current.genericToolEnabled,
            legacy,
            defaults = owner.subagents.genericDefaultsFor(row),
            specialistsEnabled = route.dispatchEnabled && (route.mode != CollaborationMode.SOLO || !chat.legacySoloRestricted(owner)),
            sources = sources,
        )
        if (edit == null) return state to current
        if (edit.revision != revision) throw MutationConflictException("Subagent permissions changed")
        val next = when (edit.action) {
            "source" -> {
                val source = requireNotNull(sources.singleOrNull { it.id == edit.source })
                val recipient = requireNotNull(source.recipients.singleOrNull { it.id == edit.recipient })
                val grants = current.externalGrants[source.id].orEmpty()
                val changed = if (edit.value == null) grants - recipient.id else grants + (recipient.id to edit.value)
                current.copy(externalGrants = if (changed.isEmpty()) current.externalGrants - source.id
                    else current.externalGrants + (source.id to changed))
            }
            "defaults" -> {
                require(defaults)
                val nextDefaults = requireNotNull(edit.defaults)
                nextDefaults.modelId?.let { id ->
                    val model = requireNotNull(route.settings.findModelById(Uuid.parse(id)))
                    require(model.type == me.rerere.ai.provider.ModelType.CHAT &&
                        model.findProvider(route.settings.providers).acceptsSavedSelection &&
                        model.findProvider(route.settings.providers, checkOverwrite = false).acceptsSavedSelection)
                }
                current.copy(genericDefaults = nextDefaults, followWorkspaceDefaults = false)
            }
            // The new-chat default lives on Assistant and never revokes a running task's grant.
            "generic" -> if (defaults) current else current.copy(genericToolEnabled = requireNotNull(edit.value))
            "enabled" -> current.copy(
                specialistOverrides = current.specialistOverrides + (mode to edit.value),
                legacySoloOptOut = current.legacySoloOptOut && mode != CollaborationMode.SOLO,
            )
            else -> throw IllegalArgumentException("Unknown subagent action")
        }
        return state to if (next == current) current else next.copy(revision = current.revision + 1)
    }

    private fun serverAuthorizationNotice(id: Uuid) = when (mcp.syncingStatus.value[id]) {
        McpStatus.NeedsAuthorization -> R.string.setting_mcp_page_oauth_required
        McpStatus.Authorizing -> R.string.setting_mcp_page_oauth_authorizing
        else -> null
    }

    private fun externalSources(route: CompanionRoute, scope: Scope): List<SubagentState.Source> {
        val owner = route.assistant
        val generic = owner.subagents.genericDefaultsFor(scope.workspace)
        val people = (route.presets + scope.roles.filter { it.libraryPresetId == null })
            .filter { it.builtinKind == null }.distinctBy { it.id }
        val names = people.associate { it.id to (it.name to it.key) } + mapOf(
            GENERIC_EXPERT_ID to (context.getString(R.string.dispatch_generic) to "default"),
            "companion" to (context.getString(R.string.specialist_steward) to "Trine"),
        )
        val selected = people.associate { it.id to owner.workerSources(it.id, it.capabilities) } + mapOf(
            GENERIC_EXPERT_ID to owner.workerSources(GENERIC_EXPERT_ID, generic.capabilities, generic),
            "companion" to owner.workerSources("companion", setOf(SpecialistCapability.MEMORY_READ)),
        )
        fun source(id: String, name: String, enabled: Boolean, tools: List<String> = emptyList()) =
            SubagentState.Source(id, name, enabled && scope.workspace?.mode != WorkspaceMode.FREEHAND,
                names.map { (recipient, info) ->
                    SubagentState.Recipient(recipient, info.first, info.second, id in selected.getValue(recipient),
                        owner.subagents.externalGrants[id]?.get(recipient))
                }, tools)
        val memory = context.getString(if (owner.useGlobalMemory) R.string.specialist_memory_global else R.string.specialist_memory_current)
        return buildList {
            add(source("memory_read", context.getString(R.string.specialist_memory_read) + " · " + memory, owner.enableMemory))
            add(source("memory_write", context.getString(R.string.specialist_memory_write) + " · " + memory, owner.enableMemory))
            add(source("search_web", context.getString(R.string.generic_web_search), owner.enableWebSearch))
            add(source("scrape_web", context.getString(R.string.generic_web_read), owner.enableWebSearch))
            for (server in route.settings.mcpServers) {
                if (server.id !in owner.mcpServers) continue
                val options = server.commonOptions
                val notice = serverAuthorizationNotice(server.id)
                val available = options.enable && options.name.isNotBlank() && notice == null
                val tools = options.tools.map { tool ->
                    val detail = if (available && tool.enable) tool.accessSummary(context)
                        else context.getString(notice ?: R.string.external_unavailable)
                    "${tool.name} · $detail"
                }
                add(source("mcp:${server.id}", "${options.name} · ${server.id.toString().take(8)}",
                    available && options.tools.any { it.enable }, tools))
            }
        }
    }

    private fun Scope.controlled(
        route: CompanionRoute, role: WorkspaceSubagentPreset, files: Files, disabled: Set<String>,
        scriptAvailable: Boolean = true,
        sandboxViewToken: String? = null,
    ) =
        ControlledWorkspaceSubagent(
            checkNotNull(workspace), role, workspaces, route.conversation.workspaceCwd, filesScope,
            settingsStore.settingsFlow.value.promptTexts(route.assistant), files.ids, files.projection, context,
            approveScript = { args -> approvals.workspaceAction(route.key, role.name, BuiltinToolIds.CODEMODE, args) },
            overrides = route.settings.toolOverrides, disabled = disabled, scriptAvailable = scriptAvailable,
            sandboxViewToken = sandboxViewToken,
        )

    private data class Entry(
        val source: WorkspaceSubagentPreset,
        val projection: WorkspaceSubagentPreset?,
        val controlled: ControlledWorkspaceSubagent?,
        val allowContext: Boolean,
        val model: Model?,
        val target: BoardAgyHost.Target?,
        val sources: Set<String>,
        val access: Map<SpecialistCapability, List<Tool>>,
        val ids: Set<String>,
        val workspaceTools: WorkerWorkspaceTools,
        val identity: String,
        val localApproval: AgyProfileStore.ManagedLocalRoles?,
    )

    private suspend fun managedLocalRoles(
        route: CompanionRoute, workspace: WorkspaceEntity?, filesScope: String?,
    ): AgyProfileStore.ManagedLocalRoles? {
        val cli = route.conversation.cliSession ?: return null
        if (workspace == null || cli.agentId != CliAgent.AGY || workspace.remoteEnabled ||
            !AgyProfileStore.requiresManagedApproval(workspace)) return null
        val dir = workspaces.localWorkspaceDir(workspace.id, createIfMissing = false) ?: return null
        val files = workspaces.localFilesDir(workspace.id) ?: return null
        val policy = ContextJournal.policy(route.conversation.id)
        return withContext(kotlinx.coroutines.Dispatchers.IO) {
            val store = AgyProfileStore(context.filesDir)
            val guard = AgyGuardConfigStore().load(dir)
            val mode = store.resolveEffectiveMode(cli, guard, false)
            store.managedLocalRoles(workspace, cli, route.assistant, files, filesScope, route.conversation.workspaceCwd,
                guard, policy.disabledNativeTools(mode, cli.replaceWorkspaceAgentBody), policy.disabledTools)
        }
    }

    private fun signature(vararg values: Any?): String {
        val material = values.joinToString("") { part -> part?.toString()?.let { "${it.length}:$it" } ?: "-" }
        return MessageDigest.getInstance("SHA-256").digest(material.toByteArray()).toHexString()
    }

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
        val issued = scope(route)
        val freehand = issued.workspace?.mode == me.rerere.rikkihub.data.db.entity.WorkspaceMode.FREEHAND
        val wantsGeneric = (dispatch || nested || cli?.agentId == CliAgent.AGY || freehand) && route.canIssueWorker(dispatch, delegatedBy)
        val named = !nested && route.canIssueSpecialists(dispatch)
        val selection = if (named) route.config.enabledSpecialistIds else emptySet()
        if (!named && !wantsGeneric) return Directory(null, emptyMap())

        val unavailable = linkedMapOf<String, String>()
        val codes = mutableMapOf<String, String>()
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
        val genericSources = assistant.workerSources(GENERIC_EXPERT_ID, genericDefaults.capabilities, genericDefaults)
        val delegatedSources = when {
            nested -> {
                // A descendant can only use the intersection of every issuer's grants.
                val work = checkNotNull(currentCoroutineContext()[WorkRun])
                var parent = if (executing) work.task.parentId?.let { work.ledger.get(it) } else work.task
                var inherited = genericSources
                while (parent != null && parent.role != "main") {
                    val role = parent.role
                    val policyRole = if (role == "subagent") "expert:$GENERIC_EXPERT_ID" else role
                    val disabled = ContextJournal.policy(route.conversation.id, policyRole).disabledTools
                    issuers[policyRole] = disabled
                    inherited = when (role) {
                        "subagent" -> inherited
                        "companion" -> inherited.intersect(route.companionSources())
                        else -> {
                            val id = role.removePrefix("expert:")
                            val preset = (route.presets + issued.roles).firstOrNull { it.id == id && it.enabled }
                            if (preset == null) emptySet() else inherited.intersect(assistant.workerSources(id, preset.capabilities))
                        }
                    }
                    parent = parent.parentId?.let { checkNotNull(work.ledger.get(it)) }
                }
                inherited
            }
            dispatch -> genericSources.intersect(route.companionSources())
            else -> genericSources
        }
        val inheritedRestrictions = issuers.values.flatten().mapTo(hashSetOf()) { it.removePrefix(AcpLocalBridge.NATIVE_PREFIX) }
        fun Map<SpecialistCapability, List<Tool>>.withinGrant() = if (inheritedRestrictions.isEmpty()) this
            else mapValues { (_, tools) -> tools.filterNot { it.name in inheritedRestrictions } }
        val textAgent = genericRole.copy(
            capabilities = genericDefaults.capabilities,
            modelSelection = if (genericDefaults.modelId == null) SubagentPresetModelSelection.PARENT
                else SubagentPresetModelSelection.FIXED,
            modelId = genericDefaults.modelId,
            cliEffort = genericDefaults.cliEffort,
            acceptContext = genericDefaults.allowContext,
        )
        val oldApiDirectory = if (directWorkspace && cli == null) issued.roles.mapNotNull { it.libraryPresetId }.toSet() else emptySet()
        val selected = route.presets.filter {
            it.builtinKind == null && it.id !in oldApiDirectory && (selection?.contains(it.id) ?: it.enabled)
        }
        val localApproval = if (named && !dispatch && agyTarget != null && parentModel == null && legacy != row?.id) {
            managedLocalRoles(route, row, issued.filesScope)
        } else null
        val legacyLocal = legacy != null && legacy == row?.id && (dispatch || cli != null || agyTarget != null)
        val locals = issued.roles.filter {
            (legacyLocal || it.id in localApproval?.roleIds.orEmpty()) && it.libraryPresetId == null &&
                it.builtinKind == null && (selection?.contains(it.id) ?: it.enabled)
        }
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
                val restriction = localApproval?.takeIf { source.id in it.roleIds }
                val original = issued.files(route, source, local)
                val files = if (restriction == null) original else original.copy(ids = original.ids.intersect(restriction.actions))
                val projection = files.projection
                var ids = files.ids
                files.problem?.let { (code, reason) -> reject(code, reason) }
                val primaryWorkspaceId = route.conversation.effectivePrimaryWorkspaceId(settings)
                if (row == null && primaryWorkspaceId != null &&
                    source.modelSelection == SubagentPresetModelSelection.WORKSPACE_DEFAULT &&
                    assistant.subagents.legacyWorkspaceId != null
                ) reject("workspace", collaborationStatus.workspace)
                val allowContext = source.acceptContext &&
                    (source === textAgent || primaryWorkspaceId == null || row?.subagentAllowContext == true)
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
                val sources = when {
                    restriction != null -> emptySet()
                    source === textAgent -> delegatedSources
                    else -> assistant.workerSources(source.id, source.capabilities)
                }
                var access = if (freehand) emptyMap() else externalTools(settings, assistant, sources).withinGrant()
                var canWorkOnBoard = SpecialistCapability.BOARD in source.capabilities && route.board?.locked == false &&
                    boardWorker != null && boards != null
                val model = if (target != null) null else {
                    val base = if (modelId == null) parentModel else settings.findModelById(Uuid.parse(modelId))
                    if (base == null) reject("model", collaborationStatus.modelMissing)
                    val resolved = availableSubagentPresetModel(
                        settings, base, workspaceModel, source, checkConfig = false, requiresTools = false,
                    ) ?: reject("model", collaborationStatus.roleModel)
                    if (!isToolCapableChatModel(resolved)) {
                        access = emptyMap()
                        ids = emptySet()
                        canWorkOnBoard = false
                    }
                    presetModelConfigConflict(resolved, source)?.let { reason ->
                        reject("conflict", "${collaborationStatus.modelConflict} $reason")
                    }
                    resolved
                }
                val rolePolicy = ContextJournal.policy(route.conversation.id, "expert:${source.libraryPresetId ?: source.id}")
                val effectiveTools = WorkerWorkspaceTools(
                    row, ids, route.settings.toolOverrides, rolePolicy.disabledTools, scriptAvailable = restriction == null,
                )
                val rowSandboxToken = if (row?.isSandbox == true) workspaces.sandboxViewToken(row.id) else null
                val material = arrayOf(
                    local, WorkspaceSubagentPresets.executionFingerprint(listOfNotNull(source, projection)),
                    row?.id, row?.let { workspaceToolViewFingerprint(it, workspaces.runtimeGate.currentViewEpoch(it.id), rowSandboxToken) },
                    ids.sorted(), row?.let { ws -> (ids + BuiltinToolIds.SUBAGENT).sorted().map {
                        workspaces.runtimeGate.currentToolEpoch(ws.id, it)
                    } }, allowContext, model?.id, model?.modelId, model?.findProvider(settings.providers)?.id, target?.hostKey,
                    accessIdentity(settings, assistant, access), canWorkOnBoard,
                    rolePolicy.copy(compressionHint = null),
                )
                if (canWorkOnBoard) boardKeys += key
                val controller = if (effectiveTools.exposed.isEmpty()) null else issued.controlled(
                    route, source, files, rolePolicy.disabledTools, scriptAvailable = restriction == null,
                    sandboxViewToken = rowSandboxToken,
                )
                fun binding(routeId: String): String {
                    val base = signature(routeId, *material)
                    return if (restriction == null) base else signature(base, restriction.guard.config, restriction.confirmDispatch)
                }
                val stable = binding(route.identity)
                channelIdentities[key] = if (route.channelIdentity == route.identity) stable else binding(route.channelIdentity)
                entries[key] = Entry(source, projection, controller, allowContext, model, target, sources, access, ids, effectiveTools, stable, restriction)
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
                val actor = checkNotNull(route.conversation.effectiveAssistant(latest))
                check(route.conversation.effectiveWorkspaceIds(latest) == route.conversation.effectiveWorkspaceIds(settings) &&
                    route.conversation.effectiveWorkspaceBindingId(latest) == route.conversation.effectiveWorkspaceBindingId(settings) &&
                    actor.enabled && actor.subagents == assistant.subagents)
                if (source !== textAgent && (entry.projection == null || entry.projection.libraryPresetId != null)) {
                    val live = library?.list()?.presets?.singleOrNull { it.id == source.id }
                    check(live != null && live.executionRevision == source.executionRevision &&
                        WorkspaceSubagentPresets.sameExecution(source, live))
                }
                entry.model?.let { model ->
                    check(latest.findModelById(model.id) == model)
                    check(model.findProvider(latest.providers).acceptsSavedSelection &&
                        model.findProvider(latest.providers, checkOverwrite = false).acceptsSavedSelection &&
                        model.findProvider(latest.providers) == model.findProvider(settings.providers))
                }
                val freshAccess = if (freehand || entry.model?.let(::isToolCapableChatModel) == false) {
                    emptyMap()
                } else externalTools(latest, actor, entry.sources).withinGrant()
                check(accessIdentity(latest, actor, freshAccess) == accessIdentity(settings, assistant, entry.access))
                if (row != null && (entry.controlled != null || entry.localApproval != null || entry.allowContext || source === textAgent ||
                        source.modelSelection == SubagentPresetModelSelection.WORKSPACE_DEFAULT && row.subagentModelId != null)
                ) {
                    val live = checkNotNull(workspaces.getById(row.id))
                    check(live.subagentModelId == row.subagentModelId && live.subagentAllowContext == row.subagentAllowContext)
                    if (source === textAgent) check(actor.subagents.genericDefaultsFor(live) == genericDefaults)
                    entry.projection?.takeIf { entry.controlled != null || entry.localApproval != null }?.let {
                        val latest = checkNotNull(live.controlledSubagentToolIds(it))
                        val restriction = entry.localApproval
                        if (restriction == null) check(latest == entry.ids) else {
                            check(managedLocalRoles(route, live, issued.filesScope) == restriction)
                            check(latest.intersect(restriction.actions) == entry.ids)
                        }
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
                if ((source === textAgent && genericDefaults.requireApproval || entry.localApproval?.confirmDispatch == true) &&
                    (work == null || !work.resuming || work.ledger.history(work.task) == null)
                ) {
                    val label = entry.model?.let { it.displayName.ifBlank { it.modelId } }
                        ?: entry.target?.cli?.modelId ?: "Antigravity"
                    val summary = listOfNotNull(
                        request.subagentString("prompt") ?: request.subagentString("task"),
                        request.subagentString("context"), request.subagentString("summary"), request.subagentString("excerpts"),
                    ).joinToString("\n\n")
                    val approved = approvals.ask(
                        route.key, label, false, "dispatch", "", null, summary,
                        SpecialistApprovals.Dispatch(route, source === textAgent, dispatch, delegatedBy, stillCurrent),
                    )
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
        fun Entry.toolNames(): List<String> {
            val actions = workspaceTools.exposed.values
            val disabled = ContextJournal.policy(route.conversation.id, "expert:${source.libraryPresetId ?: source.id}").disabledTools
            return (actions + access.values.flatten().map { it.name } +
                if (source.key in boardKeys) listOf("board_*") else emptyList()).filterNot { it in disabled }
        }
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
            )
        }
        val people = entries.values.filter { it.source.id != GENERIC_EXPERT_ID && it.source.builtinKind == null }
        val labels = sourceLabels(route)
        val roleTools = people.associate { person ->
            val workspaceLabels = person.workspaceTools.labels(context.getString(R.string.external_asks))
            (person.source.libraryPresetId ?: person.source.id) to person.toolNames().map { name ->
                workspaceLabels[name] ?: labels[name] ?: name
            }
        }
        val names = people.map { person ->
            val name = person.source.name
            if (people.count { it.source.name == name } > 1) "$name · ${person.source.key}" else name
        }
        return Directory(tool, unavailable, identities, preview, boardKeys, names, codes, field, channelIdentities, roleTools)
    }

    private fun parameters(dispatch: Boolean, keys: Set<String>, context: Boolean): InputSchema.Obj {
        val selector = if (dispatch) "specialist" else "agent"
        val assignment = if (dispatch) "task" else "prompt"
        fun string(hint: String) = buildJsonObject {
            put("type", "string")
            put("description", hint)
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
                key !in fields || value !is JsonPrimitive || !value.isString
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
                if (independent) it.forSubagent(source, independent = true) else it
            }
            val initial = currentTools()?.tools.orEmpty()
            if (initial.mapNotNull { it.workspaceIdentity?.stableId }.any { it !in entry.ids && it != BuiltinToolIds.CODEMODE }) {
                return failParts("unavailable", "Workspace tools changed. Retry with the current directory.", source.name, progress)
            }
            val workspaceIds = initial.mapNotNullTo(mutableSetOf()) { it.workspaceIdentity?.stableId }
            val runId = Uuid.random().toString()
            val bound = route.board
            val board = if (!independent && entry.model?.let(::isToolCapableChatModel) != false && SpecialistCapability.BOARD in source.capabilities &&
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
                if (workspaceIds.any { it !in specialistReadIds }) add(SpecialistCapability.WORKSPACE_WRITE)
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
                    .withServerApprovals(route.assistant, route.key, source.name, requireCurrent)
                    .mapValues { (_, tools) -> tools.map(run::authorized) }
                val collaboration = if (work == null || entry.model?.let(::isToolCapableChatModel) == false) emptyList() else {
                    val worker = if (!work.config.allowRedispatch || entry.localApproval != null) null else directory(
                        route, entry.model, entry.target, dispatch = false, delegatedBy = work.task.role,
                        stillCurrent = { requireCurrent(); true },
                    ).tool
                    (work.communicationTools(route.settings, route.assistant) + listOfNotNull(worker)).map(run::authorized)
                }
                withFreehandWorker(context, workspaces, scope.workspace, route, entry.model, initial, runId) {
                    if (entry.target != null) {
                        val tools = initial.mapNotNull { tool ->
                            val restriction = entry.localApproval
                            val action = tool.workspaceIdentity?.stableId
                            if (restriction != null && action !in restriction.actions) return@mapNotNull null
                            val guarded = tool.withWorkerApproval { id, args ->
                                approvals.workspaceAction(route.key, source.name, id, args).also { if (it) requireCurrent() }
                            }
                            if (restriction == null) run.authorized(guarded) else run.authorized(guarded.copy(
                                execute = { args ->
                                    restriction.checkAction(checkNotNull(action), args.jsonObject)
                                    guarded.execute(args)
                                },
                                executeWithContext = guarded.executeWithContext?.let { execute ->
                                    { args, execution ->
                                        restriction.checkAction(checkNotNull(action), args.jsonObject)
                                        execute(args, execution)
                                    }
                                },
                            ))
                        } + extra.values.flatten() + run.boardTools + collaboration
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
                            approveWorkspace = { name, id, args -> approvals.workspaceAction(route.key, name, id, args) },
                            parentAssistant = if (snapshot == null) route.assistant.withWorkspace(null)
                                else scope.workspace?.id?.let(Uuid::parseOrNull)?.let { route.assistant.withWorkspaceIds(listOf(it)) }
                                    ?: route.assistant.withWorkspace(null),
                            parentModel = checkNotNull(entry.model),
                            cwd = route.conversation.workspaceCwd.takeIf { snapshot != null },
                            allowContext = entry.allowContext,
                            subagentCliEffort = source.cliEffort,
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
                                    current
                                }
                            },
                            preset = source.takeUnless { it.key == WorkspaceSubagentPresets.DEFAULT_AGENT },
                            texts = settingsStore.settingsFlow.value.promptTexts(route.assistant),
                            additionalTools = { extra },
                            workerTools = { collaboration },
                        )
                    }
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
        val external = if (names.any { it.startsWith("mcp__") }) {
            settings.offeredMcpTools(assistant).byWireName().filterKeys { it in names }.toSortedMap()
        } else emptyMap()
        return signature(
            names, assistant.memoryId.takeIf { names.any { it in MemoryToolNames.ALL } },
            external.values.map { it.authorization },
            external.values.map { it.serverId to it.tool },
            if (web) settings.searchServices.getOrNull(settings.searchServiceSelected) else null,
            if (web) settings.searchCommonOptions else null,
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
        val name = role?.name ?: context.getString(R.string.specialist_steward)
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

    private fun CompanionRoute.companionSources(): Set<String> = assistant.workerSources(
        specialist?.id ?: "companion", specialist?.capabilities ?: setOf(SpecialistCapability.MEMORY_READ),
    )

    private fun sourceLabels(route: CompanionRoute) = buildMap {
        val actor = route.assistant
        if (actor.enableMemory) {
            val scope = context.getString(if (actor.useGlobalMemory) R.string.specialist_memory_global else R.string.specialist_memory_current)
            for (name in MemoryToolNames.ALL) put(name, "$name · $scope")
        }
        if (actor.enableWebSearch) {
            val service = route.settings.searchServices.getOrNull(route.settings.searchServiceSelected)?.displayName
            put(BuiltinToolIds.SEARCH_WEB, listOfNotNull(context.getString(R.string.generic_web_search), service).joinToString(" · "))
            put(BuiltinToolIds.SCRAPE_WEB, context.getString(R.string.generic_web_read))
        }
        for ((name, policy) in route.settings.offeredMcpTools(actor).byWireName()) {
            put(name, policy.accessLabel(context))
        }
    }

    internal fun workerTools(
        settings: Settings, assistant: Assistant, defaults: GenericSubagentDefaults,
        preset: WorkspaceSubagentPreset?, conversation: String?,
        conversationSnapshot: Conversation? = null,
        current: suspend () -> Boolean,
    ): Map<SpecialistCapability, List<Tool>> {
        val sources = if (preset == null) assistant.workerSources(GENERIC_EXPERT_ID, defaults.capabilities, defaults)
            else assistant.workerSources(preset.libraryPresetId ?: preset.id, preset.capabilities)
        val access = externalTools(settings, assistant, sources)
        if (access.isEmpty()) return emptyMap()
        return access.withServerApprovals(assistant, conversation, preset?.name ?: context.getString(R.string.dispatch_generic)) {
            check(current()) { collaborationStatus.accessChanged }
            val live = settingsStore.settingsFlow.value
            val latest = checkNotNull(conversationSnapshot?.effectiveAssistant(live) ?: live.getAssistantById(assistant.id))
            check(latest.subagents == assistant.subagents && latest.enabled && latest.workspaceIds == assistant.workspaceIds)
        }
    }

    private fun Map<SpecialistCapability, List<Tool>>.withServerApprovals(
        assistant: Assistant, conversation: String?, name: String?, requireCurrent: suspend () -> Unit,
    ): Map<SpecialistCapability, List<Tool>> {
        if (get(SpecialistCapability.WEB_AND_EXTERNAL).orEmpty().none { it.name.startsWith("mcp__") }) return this
        val issued = mcp.getLiveTools(assistant).byWireName()
        return mapValues { (_, tools) ->
            tools.map { tool ->
                if (!tool.name.startsWith("mcp__")) return@map tool
                val policy = issued.getValue(tool.name)
                approvals.mcpTool(tool, policy, conversation, name ?: context.getString(R.string.specialist_steward),
                    policy.tool.accessSummary(context), requireCurrent)
            }
        }
    }

    private fun externalTools(
        settings: Settings,
        assistant: Assistant,
        allowed: Set<String>,
    ): Map<SpecialistCapability, List<Tool>> = buildMap {
        if (assistant.enableMemory) {
            val tools = buildMemoryTools(memories, assistant.memoryId, allowConflictRead = "memory_read" in allowed)
            if ("memory_read" in allowed) {
                put(SpecialistCapability.MEMORY_READ, tools.filter { it.name in setOf(MemoryToolNames.READ, MemoryToolNames.LIST) })
            }
            if ("memory_write" in allowed) {
                put(SpecialistCapability.MEMORY_WRITE, tools.filter { it.name in MemoryToolNames.WRITES })
            }
        }
        if (allowed.isNotEmpty()) {
            val tools = buildList {
                if (assistant.enableWebSearch) addAll(createSearchTools(settings).filter { it.name in allowed })
                for ((wire, issued) in settings.offeredMcpTools(assistant).byWireName()) {
                    val (id, _, tool) = issued
                    if ("mcp:$id" !in allowed || serverAuthorizationNotice(id) != null) continue
                    val server = settings.mcpServers.singleOrNull { it.id == id } ?: continue
                    add(Tool(
                        name = wire,
                        description = "${issued.accessLabel(context)}\n${tool.description.orEmpty()}",
                        needsApproval = { issued.needsApproval },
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
            if (tools.isNotEmpty()) put(SpecialistCapability.WEB_AND_EXTERNAL, tools)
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
        val local = scope.roles.any { it === preset }
        val files = scope.files(route, preset, local)
        val restriction = if (local && agy && route.assistant.subagents.legacyWorkspaceId != scope.workspace?.id) {
            managedLocalRoles(route, scope.workspace, scope.filesScope)?.takeIf { id in it.roleIds }
        } else null
        val ids = if (restriction == null) files.ids else files.ids.intersect(restriction.actions)
        val supportsTools = agy || model?.let(::isToolCapableChatModel) == true
        val surface = WorkerWorkspaceTools(
            scope.workspace, if (supportsTools) ids else emptySet(), route.settings.toolOverrides,
            policy.disabledTools, scriptAvailable = restriction == null,
        )
        val workspace = surface.labels(context.getString(R.string.external_asks))
        val sources = if (restriction != null) emptySet() else route.assistant.workerSources(id, preset.capabilities, defaults.takeIf { generic })
        val external = if (!supportsTools || scope.workspace?.mode == WorkspaceMode.FREEHAND) emptyMap()
            else externalTools(route.settings, route.assistant, sources)
        val definitions = external.values.flatten().associateBy { it.name }
        val contact = if (agy || model?.let(::isToolCapableChatModel) == true) {
            WorkRun.communication(route.config, role, child = true, overrides = route.settings.toolOverrides,
                texts = route.settings.promptTexts(route.assistant)).singleOrNull()
        } else null
        val tools = (workspace.keys + external.values.flatten().map { it.name } + draft?.tools.orEmpty().map { it.name } +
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
        val expertOrigin = when {
            generic -> "generic_subagent/${route.assistant.id}"
            !local -> "subagent/${preset.id}"
            else -> null
        }
        val ws = scope.workspace
        val workspaceOrigin = ws?.id?.let { "workspace/$it" }
        val baseSystem = policy.instructions(system)
        val systemSegments = mutableListOf(
            ContextSegment("role_prompt", preset.name, baseSystem, preset.key, expertOrigin),
        )
        val activeNonWsTools = (external.values.flatten() + draft?.tools.orEmpty() + listOfNotNull(contact))
            .filterNot { it.name in policy.disabledTools }
        val fullSystem = when {
            agy -> {
                val agyWsTools = if (ws != null && surface.exposed.isNotEmpty()) {
                    val wsMode = if (ws.mode == WorkspaceMode.FREEHAND) me.rerere.ai.ui.WorkspaceToolMode.FREEHAND
                        else me.rerere.ai.ui.WorkspaceToolMode.NORMAL
                    surface.exposed.map { (stableId, wireName) ->
                        Tool(
                            name = wireName,
                            description = "",
                            workspaceIdentity = me.rerere.ai.ui.WorkspaceToolIdentity(ws.id, stableId, mode = wsMode),
                            execute = { emptyList() },
                        )
                    }
                } else emptyList()
                val full = route.agyWorkspaceInstructions(baseSystem, agyWsTools)
                if (full != baseSystem) {
                    val extra = full.removePrefix(baseSystem).trim()
                    if (extra.isNotEmpty()) {
                        systemSegments += ContextSegment(
                            kind = "workspace_instructions",
                            label = context.getString(R.string.ctx_seg_workspace_guide),
                            text = extra,
                            source = "workspace",
                            origin = workspaceOrigin,
                        )
                    }
                }
                full
            }
            ws?.mode == WorkspaceMode.FREEHAND && model != null -> {
                val executor = runCatching {
                    me.rerere.rikkihub.data.freehand.FreehandBashExecutor.create(
                        context.noBackupFilesDir,
                        java.io.File(context.filesDir, me.rerere.rikkihub.data.files.FileFolders.UPLOAD),
                        workspaces, ws, route.conversation, model, route.assistant,
                        workerId = "preview", role = role,
                    )
                }.getOrNull()
                val freehandPrompt = try {
                    val wireName = surface.exposed[BuiltinToolIds.BASH]
                    val previewTools = listOfNotNull(wireName?.let { Tool(name = it, description = "", execute = { emptyList() }) }) + activeNonWsTools
                    executor?.prompt(wireName, previewTools, route.settings.promptTexts(route.assistant))
                } finally {
                    executor?.close()
                }
                if (!freehandPrompt.isNullOrBlank()) {
                    systemSegments += ContextSegment(
                        kind = "freehand_guide",
                        text = freehandPrompt.trim(),
                        source = "Freehand",
                        origin = workspaceOrigin,
                    )
                    "$baseSystem\n$freehandPrompt"
                } else baseSystem
            }
            model != null -> {
                val toolTexts = route.settings.promptTexts(route.assistant)
                    .withToolNames { BuiltinToolCatalog[it]?.resolvedName(route.settings.toolOverrides) }
                val wsSnapshot = if (ws != null && surface.exposed.isNotEmpty()) {
                    runCatching {
                        workspaces.runtimeGate.withSnapshot(ws.id) { epochs ->
                            val sandboxCfg = if (ws.isSandbox) workspaces.sandboxConfig(ws.id) else null
                            val sandboxPublicHost = if (ws.isSandbox) workspaces.sandboxEffectivePublicHost(ws.id) else null
                            val sandboxPublicAccessEnabled = if (ws.isSandbox) workspaces.sandboxPublicAccessEnabled(ws.id) else false
                            val sandboxViewToken = if (ws.isSandbox) workspaces.sandboxViewToken(ws.id) else null
                            createWorkspaceToolSnapshot(
                                workspace = ws,
                                workspaceRepository = workspaces,
                                cwd = route.conversation.workspaceCwd,
                                includeSubagent = false,
                                toolRunner = WorkspaceGateToolRunner(workspaces.runtimeGate),
                                caller = WorkspaceToolCaller.SUBAGENT_CHILD,
                                loadWorkspace = { ws },
                                placeholders = builtinToolPlaceholders(cwd = route.conversation.workspaceCwd, workspaceName = ws.name, texts = toolTexts),
                                snapshotEpochs = epochs,
                                exposedTargets = workspaces.executionMountTargets(ws, scope.filesScope),
                                filesScope = scope.filesScope,
                                remotePath = if (ws.isSsh) workspaces.remotePath(ws.id) else null,
                                useSkillWireName = null,
                                texts = toolTexts,
                                overrides = route.settings.toolOverrides,
                                childToolIds = surface.actions.keys,
                                disabledTools = policy.disabledTools,
                                sandboxWorkspaceDir = sandboxCfg?.normalizedWorkspaceDir(),
                                sandboxEffectivePublicHost = sandboxPublicHost,
                                sandboxPublicAccessEnabled = sandboxPublicAccessEnabled,
                                sandboxIdleMinutes = sandboxCfg?.effectiveIdleMinutes(),
                                sandboxAutoPause = sandboxCfg?.autoPause ?: true,
                                sandboxViewToken = sandboxViewToken,
                            ).forSubagent(if (generic) null else preset, ids)
                        }
                    }.getOrNull()
                } else null
                val combinedTools = ((wsSnapshot?.tools.orEmpty()) + activeNonWsTools)
                    .distinctBy { it.name }
                    .filterNot { it.name in policy.disabledTools }
                val chatSnapshot = policy.filter(
                    ChatToolSnapshot(
                        tools = combinedTools,
                        bindings = combinedTools.associateBy { it.name },
                        workspaceCapabilities = wsSnapshot?.capabilities,
                        texts = toolTexts,
                        globalTexts = route.settings.promptTexts(null),
                    ),
                )
                val (ownRaw, ownSegments) = buildRequestPromptParts(
                    assistant = route.assistant,
                    memories = emptyList(),
                    settings = route.settings,
                    snapshot = chatSnapshot,
                    model = model,
                    messages = emptyList(),
                    includeMemory = false,
                )
                systemSegments += ownSegments
                val withOwn = baseSystem + ownRaw
                if (ws != null && wsSnapshot != null) {
                    val beforeMsg = me.rerere.ai.ui.UIMessage.system(withOwn).copy(isSynthetic = true)
                    val ctx = me.rerere.rikkihub.data.ai.transformers.TransformerContext(
                        context = context,
                        model = model,
                        assistant = route.assistant,
                        settings = route.settings,
                        workspaceCwd = route.conversation.workspaceCwd,
                        exposeUpload = true,
                        workspaceCwdScoped = route.conversation.workspaceCwdScoped,
                        workspaceCapabilities = wsSnapshot.capabilities,
                    )
                    val afterMsgs = runCatching {
                        me.rerere.rikkihub.data.ai.transformers.WorkspaceReminderTransformer(workspaces)
                            .transform(ctx, listOf(beforeMsg))
                    }.getOrDefault(listOf(beforeMsg))
                    val afterText = afterMsgs.firstOrNull()?.toRawText() ?: withOwn
                    if (afterText != withOwn && afterText.startsWith(withOwn)) {
                        val added = afterText.removePrefix(withOwn).removePrefix("\n\n")
                        systemSegments += splitWorkspacePromptSegments(added, ws.name, workspaceOrigin)
                    }
                    afterText
                } else withOwn
            }
            else -> baseSystem
        }
        val sections = buildList {
            add(ContextSection(
                "prompt", preset.name, fullSystem, preset.key,
                tokens = me.rerere.tavern.token.TokenCounter.count(fullSystem),
                origin = expertOrigin,
                segments = systemSegments,
            ))
            if (generic && workspace.isNotEmpty() && scope.workspace?.mode != WorkspaceMode.FREEHAND) {
                model?.providerToolPreview(context)?.let { add(it) }
            }
            if (policy.variables.isNotEmpty()) add(ContextSection("variables", "变量", policy.variables.toString(), preset.key))
            for (part in preset.promptSections) {
                add(ContextSection("template", part.title, part.content, preset.key, omitted = if (part.enabled) null else "disabled"))
            }
            for (name in tools) {
                val content = if (contact != null && name == contact.name) {
                    val schema = contact.parameters()?.let { JsonInstant.encodeToString(InputSchema.serializer(), it) }
                    listOfNotNull(contact.description, schema).joinToString("\n")
                } else workspace[name] ?: definitions[name]?.description ?: name
                add(ContextSection("tools", name, content, preset.key, omitted = if (name in policy.disabledTools) "disabled" else null))
            }
            for (item in history) {
                add(item.copy(omitted = if (item.messageId in policy.excluded) "excluded" else "resume_run_id"))
            }
            files.problem?.let { add(ContextSection("error", preset.name, it.second, preset.key)) }
        }.map { it.withSanitizedOrigins() }
        return ContextPreview(
            role, ContextMeter(model = model?.modelId ?: route.conversation.cliSession?.modelId.orEmpty(), window = model?.contextLength),
            policy, sections, (tools + policy.disabledTools).distinct(), cli = agy,
        )
    }

    suspend fun previewFusion(route: CompanionRoute, onBlocked: (String, String) -> Unit): List<String> {
        val role = checkNotNull(route.specialist)
        val current = scope(route)
        if (!route.usesAgy && route.apiModel?.let(::isToolCapableChatModel) == false) return emptyList()
        val files = current.files(route, role)
        files.problem?.let { (code, reason) ->
            onBlocked(code, reason)
            return emptyList()
        }
        val access = if (current.workspace?.mode == WorkspaceMode.FREEHAND) emptyMap()
            else externalTools(settingsStore.settingsFlow.value, route.assistant, route.companionSources())
        val labels = sourceLabels(route)
        val disabled = ContextJournal.policy(route.conversation.id, "companion").disabledTools
        val workspace = WorkerWorkspaceTools(current.workspace, files.ids, route.settings.toolOverrides, disabled)
        return buildList {
            if (route.board?.locked == false) add("board_*")
            addAll(access.values.flatten().filterNot { it.name in disabled }.map { labels[it.name] ?: it.name })
            addAll(workspace.labels(context.getString(R.string.external_asks)).values)
        }
    }

    suspend fun <T> withCompanionTools(
        route: CompanionRoute,
        stillCurrent: suspend () -> Boolean,
        block: suspend (List<Tool>) -> T,
    ): T {
        if (route.legacyBoard || route.mode == CollaborationMode.SOLO) return block(emptyList())
        val settings = settingsStore.settingsFlow.value
        val role = route.specialist
        val issued = scope(route)
        val row = issued.workspace
        if (!route.usesAgy && route.apiModel?.let(::isToolCapableChatModel) == false) {
            return withFreehandWorker(context, workspaces, row, route, route.apiModel, emptyList(), "companion") {
                block(emptyList())
            }
        }
        val allowed = if (row?.mode == WorkspaceMode.FREEHAND) emptySet() else route.companionSources()
        val agy = route.usesAgy
        val access = externalTools(settings, route.assistant, allowed)

        suspend fun requireCurrent() {
            currentCoroutineContext().ensureActive()
            check(stillCurrent()) { collaborationStatus.accessChanged }
            val latest = settingsStore.settingsFlow.value
            val actor = checkNotNull(route.conversation.effectiveAssistant(latest))
            check(actor.enabled &&
                route.conversation.effectiveWorkspaceIds(latest) == route.conversation.effectiveWorkspaceIds(settings) &&
                route.conversation.effectiveWorkspaceBindingId(latest) == route.conversation.effectiveWorkspaceBindingId(settings) &&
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
                .withServerApprovals(route.assistant, route.key, role?.name, ::requireCurrent)
            val combined = workspaceTools.map { tool ->
                tool.withWorkerApproval { id, args ->
                    approvals.workspaceAction(route.key, role?.name ?: route.assistant.name, id, args).also {
                        if (it) requireCurrent()
                    }
                }
            } + gated.values.flatten()
            check(combined.map { it.name }.distinct().size == combined.size) { collaborationStatus.toolNames }
            return withFreehandWorker(context, workspaces, row, route, route.apiModel, workspaceTools, "companion") {
                block(combined.map { it.authorized(::requireCurrent) })
            }
        }
        val disabled = ContextJournal.policy(route.conversation.id, "companion").disabledTools
        if (role != null) {
            val files = issued.files(route, role)
            files.problem?.let { error(it.second) }
            if (files.ids.isEmpty()) return offer(emptyList())
            return issued.controlled(route, role, files, disabled).run { snapshot -> offer(snapshot().tools) }
        }
        if (row == null || row.mode == WorkspaceMode.FREEHAND && issued.target == null) return offer(emptyList())
        val ids = row.specialistTools(null).orEmpty()
        if (ids.isEmpty()) return offer(emptyList())
        return withWorkspaceSubagentTools(
            row.id, workspaces, route.conversation.workspaceCwd, issued.filesScope,
            WorkspaceGateToolRunner(workspaces.runtimeGate), settings.promptTexts(route.assistant), null,
            loadWorkspace = {
                val live = checkNotNull(workspaces.getById(row.id))
                check(live.specialistTools(null) == ids)
                live
            },
            allowedStableIds = ids, context = context, overrides = route.settings.toolOverrides, disabled = disabled,
            approveScript = { args -> approvals.workspaceAction(route.key, route.assistant.name, BuiltinToolIds.CODEMODE, args) },
        ) { snapshot ->
            offer(snapshot().forSubagent(null, ids).tools)
        }
    }
}
