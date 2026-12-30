package me.rerere.rikkihub.data.ai.tools

import android.content.Context
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeToolRunner
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeCallableEntry
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeIdentifier
import me.rerere.rikkihub.data.files.FilesManager
import kotlinx.coroutines.NonCancellable
import kotlin.coroutines.EmptyCoroutineContext
import me.rerere.rikkihub.data.freehand.FreehandBashExecutor
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeSubagentGrantElement
import me.rerere.rikkihub.data.db.entity.CodemodeApprovalPolicy
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceHandleClass
import me.rerere.rikkihub.data.workspace.WorkspaceOperationKind
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.ContextRun
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.utils.JsonInstant
import kotlin.uuid.Uuid

internal fun WorkspaceEntity.controlledSubagentToolIds(
    preset: WorkspaceSubagentPreset,
): Set<String>? {
    val linked = WorkspaceSubagentPresets.tryParse(subagentPresets)?.firstOrNull { it.id == preset.id } ?: return null
    if (linked.executionRevision != preset.executionRevision || !WorkspaceSubagentPresets.sameExecution(linked, preset)) return null
    return previewControlledSubagentTools(preset)
}

/** The editor can preview a candidate assignment before the repository has published its projection. */
internal fun WorkspaceEntity.previewControlledSubagentTools(
    preset: WorkspaceSubagentPreset,
): Set<String>? {
    return specialistTools(preset)
}

internal val specialistReadIds = setOf(
    BuiltinToolIds.WORKSPACE_READ_FILE, BuiltinToolIds.WORKSPACE_LIST_FILES, BuiltinToolIds.WORKSPACE_SEARCH,
)

internal fun WorkspaceEntity.specialistTools(preset: WorkspaceSubagentPreset?): Set<String>? {
    if (preset?.enabled == false || preset?.builtinKind != null) return null
    return declaredWorkspaceToolIds(this).filterTo(linkedSetOf(), preset::allowsWorkspaceTool)
}

/** 给角色展示的入口和真正构造脚本的调用列表共用同一份授权。 */
internal class WorkerWorkspaceTools(
    private val workspace: WorkspaceEntity?,
    ids: Set<String>,
    overrides: Map<String, ToolOverride>,
    disabled: Set<String>,
    scriptAvailable: Boolean = true,
) {
    val actions: Map<String, String>
    val exposed: Map<String, String>

    init {
        val mode = workspace?.effectiveCodemodeMode ?: CodemodeMode.OFF
        fun name(id: String) = BuiltinToolCatalog.require(id).resolvedName(overrides)
        val names = ids.sorted().associateWith(::name)
        fun excluded(id: String): Boolean {
            val wire = names[id] ?: name(id)
            return wire in disabled || "rk__$wire" in disabled ||
                id !in names.values && (id in disabled || "rk__$id" in disabled)
        }
        val permitted = names.filterKeys { id ->
            !excluded(id) &&
                !(id in WorkspaceToolEnablement.discoveryIds && excluded(BuiltinToolIds.WORKSPACE_READ_FILE)) &&
                !(id == BuiltinToolIds.BASH && excluded(BuiltinToolIds.WORKSPACE_SHELL))
        }
        val script = if (mode != CodemodeMode.OFF && scriptAvailable && permitted.isNotEmpty() &&
            !excluded(BuiltinToolIds.CODEMODE)
        ) name(BuiltinToolIds.CODEMODE) else null
        actions = if (mode == CodemodeMode.ONLY && script == null) emptyMap() else permitted
        exposed = buildMap {
            if (mode != CodemodeMode.ONLY) putAll(actions)
            if (script != null) put(BuiltinToolIds.CODEMODE, script)
        }
    }

    fun labels(ask: String): Map<String, String> {
        val row = workspace ?: return emptyMap()
        val approvals = row.toolApprovalOverrides()
        val gated = actions.filterKeys { id ->
            if (id == BuiltinToolIds.BASH) resolveFreehandBashApproval(approvals, row.remoteEnabled)
            else resolveWorkspaceToolApproval(id, approvals, row.remoteEnabled)
        }
        return exposed.entries.associate { (id, name) ->
            name to when {
                id in gated -> "$name · $ask"
                id != BuiltinToolIds.CODEMODE -> name
                row.resolvedCodemodeApproval == CodemodeApprovalPolicy.ALWAYS -> "$name · $ask"
                row.resolvedCodemodeApproval == CodemodeApprovalPolicy.FOLLOW_TOOLS && gated.isNotEmpty() ->
                    "$name · $ask (${gated.values.joinToString()})"
                else -> name
            }
        }
    }
}

/** 在签发目录时捕获工作区投影。后台进程只能通过这里产生的子工具操作文件。 */
internal class ControlledWorkspaceSubagent(
    workspace: WorkspaceEntity,
    private val preset: WorkspaceSubagentPreset,
    private val repository: WorkspaceRepository,
    private val cwd: String?,
    private val filesScope: String?,
    private val texts: PromptTexts = PromptTexts.ORIGINAL_EN,
    private val allowedStableIds: Set<String>? = null,
    private val projection: WorkspaceSubagentPreset? = null,
    private val context: Context? = null,
    private val approveScript: (suspend (JsonElement) -> Boolean)? = null,
    private val overrides: Map<String, ToolOverride> = emptyMap(),
    private val disabled: Set<String> = emptySet(),
    private val scriptAvailable: Boolean = true,
    sandboxViewToken: String? = null,
) {
    private val gate = repository.runtimeGate
    private val runner = WorkspaceGateToolRunner(gate)
    private fun tools(row: WorkspaceEntity) = if (projection == null) row.specialistTools(preset)
        else row.controlledSubagentToolIds(projection)

    private val issued = tools(workspace)
    private val identity = workspaceToolIdentity(
        workspace, checkNotNull(issued).first(), runner, sandboxViewToken,
    )
    private val epochs = (issued.orEmpty() + identity.stableId).associateWith {
        gate.currentToolEpoch(workspace.id, it)
    }

    private suspend fun authorizedWorkspace(): WorkspaceEntity {
        val id = identity.workspaceId
        val current = repository.getById(id)
            ?: throw WorkspaceToolUnavailableException(identity, WorkspaceToolUnavailableException.Reason.WORKSPACE_MISSING)
        val currentSandboxToken = if (current.isSandbox) repository.sandboxViewToken(id) else null
        requireWorkspaceToolAdmissible(
            identity = identity,
            workspace = current,
            viewEpoch = gate.currentViewEpoch(id),
            caller = WorkspaceToolCaller.SUBAGENT_CHILD,
            sandboxToken = currentSandboxToken,
        )
        if (issued == null || tools(current) != issued ||
            epochs.any { (tool, epoch) -> gate.currentToolEpoch(id, tool) != epoch }
        ) {
            throw WorkspaceToolUnavailableException(
                identity, WorkspaceToolUnavailableException.Reason.GATE_DENIED,
                "Workspace specialist access changed. Request a new specialist directory.",
            )
        }
        return current
    }

    suspend fun <T> run(block: suspend (snapshot: suspend () -> WorkspaceToolSnapshot) -> T): T =
        gate.withOperation(
            workspaceId = identity.workspaceId,
            kind = WorkspaceOperationKind.TOOL,
            stableIds = epochs.keys,
            handleClass = WorkspaceHandleClass.CHILD,
            expectedToolEpochs = epochs,
            validate = {
                authorizedWorkspace()
                true
            },
        ) {
            val role = preset
            val allowed = issued.orEmpty().filterTo(linkedSetOf()) {
                role.allowsWorkspaceTool(it) && (allowedStableIds == null || it in allowedStableIds)
            }
            withWorkspaceSubagentTools(
                identity.workspaceId, repository, cwd, filesScope,
                runner, texts, role, { authorizedWorkspace() }, allowed, context, approveScript,
                overrides, disabled, scriptAvailable,
            ) { snapshot ->
                // MCP 请求来自独立的桥协程。工具在本次派活的作用域内执行，继承原任务与工作区。
                supervisorScope {
                    suspend fun execute(operation: suspend () -> List<UIMessagePart>): List<UIMessagePart> {
                        currentCoroutineContext().ensureActive()
                        val executor = currentCoroutineContext()[FreehandBashExecutor]
                        val task = async(executor ?: EmptyCoroutineContext) { operation() }
                        return try {
                            task.await()
                        } finally {
                            withContext(NonCancellable) { task.cancelAndJoin() }
                        }
                    }
                    fun bind(tool: Tool): Tool {
                        return tool.copy(
                            execute = { args -> execute { tool.execute(args) } },
                            executeWithContext = tool.executeWithContext?.let { body ->
                                { args, context -> execute { body(args, context) } }
                            },
                        )
                    }
                    try {
                        block {
                            coroutineContext.ensureActive()
                            val current = snapshot().forSubagent(role, allowed)
                            current.copy(tools = current.tools.map(::bind))
                        }
                    } finally {
                        coroutineContext.cancelChildren()
                    }
                }
            }
        }
}

/** API 与受控 CLI 共用每次重取的文件视图、子工具执行守卫和审批上下文。 */
internal suspend fun <T> withWorkspaceSubagentTools(
    workspaceId: String,
    repository: WorkspaceRepository,
    cwd: String?,
    filesScope: String?,
    runner: WorkspaceToolRunner?,
    texts: PromptTexts,
    preset: WorkspaceSubagentPreset?,
    loadWorkspace: suspend () -> WorkspaceEntity,
    allowedStableIds: Set<String>? = null,
    context: Context? = null,
    approveScript: (suspend (JsonElement) -> Boolean)? = null,
    overrides: Map<String, ToolOverride> = emptyMap(),
    disabled: Set<String>? = null,
    scriptAvailable: Boolean = true,
    conversationId: Uuid? = null,
    block: suspend (snapshot: suspend () -> WorkspaceToolSnapshot) -> T,
): T {
    val owner = conversationId ?: currentCoroutineContext()[ContextRun]?.conversationId
    val exclusions = disabled ?: owner?.let {
        ContextJournal.policy(it, "expert:${preset?.libraryPresetId ?: preset?.id ?: GENERIC_EXPERT_ID}").disabledTools
    }.orEmpty()
    val grant = currentCoroutineContext()[CodemodeSubagentGrantElement]
    val review = currentCoroutineContext()[WorkRun]?.takeIf { it.task.independent }
    suspend fun snapshot() = repository.runtimeGate.withSnapshot(workspaceId) { epochs ->
        val latest = loadWorkspace()
        val allowed = declaredWorkspaceToolIds(latest).filterTo(linkedSetOf()) { id ->
            preset.allowsWorkspaceTool(id) && (allowedStableIds == null || id in allowedStableIds) &&
                (grant?.allowedStableIds?.contains(id) != false)
        }
        val surface = WorkerWorkspaceTools(latest, allowed, overrides, exclusions, context != null && scriptAvailable)
        val sandboxCfg = if (latest.isSandbox) repository.sandboxConfig(latest.id) else null
        val sandboxPublicHost = if (latest.isSandbox) repository.sandboxEffectivePublicHost(latest.id) else null
        val sandboxPublicAccessEnabled = if (latest.isSandbox) repository.sandboxPublicAccessEnabled(latest.id) else false
        val sandboxViewToken = if (latest.isSandbox) repository.sandboxViewToken(latest.id) else null
        val issued = createWorkspaceToolSnapshot(
            workspace = latest,
            workspaceRepository = repository,
            cwd = cwd,
            includeSubagent = false,
            toolRunner = runner,
            caller = WorkspaceToolCaller.SUBAGENT_CHILD,
            loadWorkspace = { loadWorkspace() },
            placeholders = builtinToolPlaceholders(cwd = cwd, workspaceName = latest.name, texts = texts),
            snapshotEpochs = epochs,
            exposedTargets = if (review == null) repository.executionMountTargets(latest, filesScope) else emptySet(),
            filesScope = filesScope,
            remotePath = if (latest.isSsh) repository.remotePath(latest.id) else null,
            useSkillWireName = null,
            texts = texts.withToolNames { BuiltinToolCatalog[it]?.resolvedName(overrides) },
            overrides = overrides,
            childToolIds = surface.actions.keys,
            disabledTools = exclusions,
            sandboxWorkspaceDir = sandboxCfg?.normalizedWorkspaceDir(),
            sandboxEffectivePublicHost = sandboxPublicHost,
            sandboxPublicAccessEnabled = sandboxPublicAccessEnabled,
            sandboxIdleMinutes = sandboxCfg?.effectiveIdleMinutes(),
            sandboxAutoPause = sandboxCfg?.autoPause ?: true,
            sandboxViewToken = sandboxViewToken,
        )
        val visible = if (review == null) issued else {
            val restricted = issued.forSubagent(preset, allowed, independent = true)
            restricted.copy(tools = restricted.tools.map { it.reviewScope(filesScope) })
        }
        val scriptName = surface.exposed[BuiltinToolIds.CODEMODE]
        if (scriptName == null || context == null || visible.tools.isEmpty()) return@withSnapshot visible
        val identifiers = CodemodeIdentifier.assignIdentifiers(visible.tools.map { it.name to requireNotNull(it.workspaceIdentity).stableId })
        val entries = visible.tools.map { tool ->
            val id = requireNotNull(tool.workspaceIdentity).stableId
            CodemodeCallableEntry(
                stableId = id, originalName = tool.name, jsName = identifiers.getValue(id),
                namespace = "workspace", description = tool.description, parameters = tool.parameters(), tool = tool,
            )
        }
        val initialSandboxTokens = if (latest.isSandbox && sandboxViewToken != null) {
            mapOf(latest.id to sandboxViewToken)
        } else {
            emptyMap()
        }
        val code = CodemodeToolRunner(
            workspace = latest, filesScope = filesScope, policyEpoch = visible.policyEpoch,
            entries = entries, workspaceRuntimeGate = repository.runtimeGate,
            loadWorkspace = { loadWorkspace() }, filesDir = context.filesDir, cacheDir = context.cacheDir,
            filesManager = org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<FilesManager>(),
            mcpManager = null, assistantId = null, conversationId = null,
            exposesToolOutputs = visible.capabilities.exposesToolOutputs, hasReadbackTool = visible.capabilities.hasReadbackTool,
            workerApproval = approveScript ?: { false },
            initialSandboxViewTokens = initialSandboxTokens,
            loadSandboxViewToken = { id -> repository.sandboxViewToken(id) },
        ).buildTool()
        val catalog = entries.joinToString("\n") { "tools.${it.jsName}: ${it.description}" }
        val identity = workspaceToolIdentity(latest, BuiltinToolIds.CODEMODE, runner, sandboxViewToken)
        val script = code.copy(name = scriptName, workspaceIdentity = identity, description = code.description + "\n" + catalog)
            .withWorkspaceExecutionGuard(
                identity = identity,
                loadWorkspace = { loadWorkspace() },
                toolRunner = runner,
                caller = WorkspaceToolCaller.SUBAGENT_CHILD,
                workspaceRepository = repository,
                filesScope = filesScope,
            )
        val exposed = visible.tools.filter { it.workspaceIdentity?.stableId in surface.exposed } + script
        visible.copy(
            tools = exposed,
            capabilities = visible.capabilities.copy(
                availableToolNames = exposed.associate { requireNotNull(it.workspaceIdentity).stableId to it.name },
                codemodeMode = latest.effectiveCodemodeMode,
                codemodeCallableTools = entries.associate { it.stableId to it.jsName },
                codemodeWireName = script.name, codemodeCatalogBlock = catalog, codemodeManagedToolCount = entries.size,
            ),
            forbidden = visible.forbidden - script.name,
            wirePolicy = visible.wirePolicy.copy(forbiddenWireNames = visible.wirePolicy.forbiddenWireNames - script.name),
        )
    }
    return block(::snapshot)
}


internal fun Tool.reviewScope(filesScope: String?): Tool {
    val id = workspaceIdentity?.stableId
    if (id !in specialistReadIds) return this
    val directory = filesScope?.let { "/workspace/$it" } ?: "/workspace"
    fun checkPath(args: JsonElement) {
        val path = args.jsonObject["path"]?.jsonPrimitive?.content ?: directory
        require((path == directory || path.startsWith("$directory/")) && ".." !in path.split('/') && '\\' !in path) {
            "Independent reviews can only access the original workspace directory."
        }
    }
    return copy(
        execute = { args -> checkPath(args); execute(args) },
        executeWithContext = executeWithContext?.let { body ->
            { args, context -> checkPath(args); body(args, context) }
        },
    )
}

internal suspend fun SpecialistApprovals.workspaceAction(
    conversation: String,
    role: String,
    id: String,
    args: JsonElement,
): Boolean {
    val input = args.jsonObject
    val target = (input["path"] ?: input["cwd"])?.jsonPrimitive?.content.orEmpty()
    return ask(conversation, role, false, "workspace:$id", target, null, args.toString())
}

internal fun Tool.withWorkerApproval(
    approve: suspend (String, JsonElement) -> Boolean,
): Tool {
    val id = workspaceIdentity?.stableId ?: return this
    suspend fun invoke(args: JsonElement, body: suspend () -> List<UIMessagePart>): List<UIMessagePart> {
        if (needsApproval(args) && !approve(id, args)) {
            return listOf(UIMessagePart.Text("The user declined $name. This action was not executed. Continue other work."))
        }
        currentCoroutineContext().ensureActive()
        return body()
    }
    val tool = this
    return copy(
        needsApproval = { false },
        execute = { args -> invoke(args) { tool.execute(args) } },
        executeWithContext = tool.executeWithContext?.let { execute ->
            { args, execution -> invoke(args) { execute(args, execution) } }
        },
    )
}
