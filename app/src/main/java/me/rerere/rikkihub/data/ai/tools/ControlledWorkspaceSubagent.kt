package me.rerere.rikkihub.data.ai.tools

import kotlinx.coroutines.NonCancellable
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
import me.rerere.rikkihub.data.book.BookStore
import me.rerere.rikkihub.data.book.history.BookHistory
import me.rerere.rikkihub.data.book.history.HistorySource
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceHandleClass
import me.rerere.rikkihub.data.workspace.WorkspaceOperationKind
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.utils.JsonInstant
import kotlin.uuid.Uuid

/** 无法走交互审批的入口只可使用已启用、无需审批的工作区工具。null 表示派活本身不可用。 */
internal fun WorkspaceEntity.controlledSubagentToolIds(
    preset: WorkspaceSubagentPreset,
    includeBookTools: Boolean,
): Set<String>? {
    val linked = WorkspaceSubagentPresets.tryParse(subagentPresets)?.firstOrNull { it.id == preset.id } ?: return null
    if (linked.executionRevision != preset.executionRevision || !WorkspaceSubagentPresets.sameExecution(linked, preset)) return null
    return previewControlledSubagentTools(preset, includeBookTools)
}

/** The editor can preview a candidate assignment before the repository has published its projection. */
internal fun WorkspaceEntity.previewControlledSubagentTools(
    preset: WorkspaceSubagentPreset,
    includeBookTools: Boolean,
): Set<String>? {
    if (BuiltinToolIds.SUBAGENT !in declaredWorkspaceToolIds(this)) return null
    val approvals = runCatching { JsonInstant.decodeFromString<Map<String, Boolean>>(toolApprovals) }.getOrNull()
        ?: return null
    if (resolveWorkspaceToolApproval(BuiltinToolIds.SUBAGENT, approvals, remoteEnabled)) return null
    return specialistTools(preset, includeBookTools, approvals)
}

internal val specialistReadIds = setOf(
    BuiltinToolIds.WORKSPACE_READ_FILE, BuiltinToolIds.BOOK_CONTENTS, BuiltinToolIds.BOOK_READ,
    BuiltinToolIds.BOOK_SEARCH, BuiltinToolIds.STR_REPLACE_EDITOR,
)

/** 专家库直接派发不使用旧工作区的 subagent 工具。总管没有专家预设，仅能查看文件。 */
internal fun WorkspaceEntity.specialistTools(
    preset: WorkspaceSubagentPreset?,
    includeBookTools: Boolean,
    approvals: Map<String, Boolean>? = runCatching { JsonInstant.decodeFromString<Map<String, Boolean>>(toolApprovals) }.getOrNull(),
): Set<String>? {
    if (mode == WorkspaceMode.FREEHAND || hasConflictingModeFlags) return emptySet()
    if (effectiveCodemodeMode == CodemodeMode.ONLY || approvals == null ||
        preset?.enabled == false || preset?.builtinKind != null
    ) return null
    return declaredWorkspaceToolIds(this).filterTo(linkedSetOf()) { id ->
        (if (preset == null) id in specialistReadIds else preset.allowsWorkspaceTool(id)) &&
            (includeBookTools || id !in WorkspaceToolEnablement.bookToolIds) &&
            (!bookMode || id != BuiltinToolIds.BASH && id != BuiltinToolIds.WORKSPACE_SHELL) &&
            !resolveWorkspaceToolApproval(id, approvals, remoteEnabled)
    }
}

/** 在签发目录时捕获工作区投影。后台进程只能通过这里产生的子工具操作文件。 */
internal class ControlledWorkspaceSubagent(
    workspace: WorkspaceEntity,
    private val preset: WorkspaceSubagentPreset,
    private val repository: WorkspaceRepository,
    private val cwd: String?,
    private val filesScope: String?,
    private val persistentBashSessionManager: WorkspacePersistentBashSessionManager?,
    private val bookStore: BookStore?,
    private val texts: PromptTexts = PromptTexts.ORIGINAL_EN,
    private val allowedStableIds: Set<String>? = null,
    private val projection: WorkspaceSubagentPreset? = null,
) {
    private val gate = repository.runtimeGate
    private val runner = WorkspaceGateToolRunner(gate)
    private val workspaceRemote = workspace.remoteEnabled
    private val bookMode = workspace.bookMode
    private val includeBookTools = filesScope == null && bookStore != null
    private fun tools(row: WorkspaceEntity) = if (projection == null) row.specialistTools(preset, includeBookTools)
        else row.controlledSubagentToolIds(projection, includeBookTools)

    private val issued = tools(workspace)
    private val identity = workspaceToolIdentity(
        workspace, if (projection == null) checkNotNull(issued).first() else BuiltinToolIds.SUBAGENT, runner,
    )
    private val epochs = (issued.orEmpty() + identity.stableId).associateWith {
        gate.currentToolEpoch(workspace.id, it)
    }

    private suspend fun authorizedWorkspace(): WorkspaceEntity {
        val id = identity.workspaceId
        val current = repository.getById(id)
            ?: throw WorkspaceToolUnavailableException(identity, WorkspaceToolUnavailableException.Reason.WORKSPACE_MISSING)
        requireWorkspaceToolAdmissible(identity, current, gate.currentViewEpoch(id))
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
            // 仅在作品模式下要求写入必须归属主会话或协作会话的一轮。
            val role = if (!bookMode || BookHistory.currentSource() is HistorySource.Ai) preset else preset.copy(
                capabilities = preset.capabilities - SpecialistCapability.WORKSPACE_WRITE - SpecialistCapability.WORKSPACE_SHELL,
            )
            val allowed = issued.orEmpty().filterTo(linkedSetOf()) {
                role.allowsWorkspaceTool(it) && (allowedStableIds == null || it in allowedStableIds)
            }
            withWorkspaceSubagentTools(
                identity.workspaceId, repository, cwd, filesScope, persistentBashSessionManager,
                bookStore, runner, texts, role, { authorizedWorkspace() }, allowed,
            ) { snapshot ->
                // MCP 请求来自独立的桥协程。工具在本次派活的作用域内执行，继承书稿来源和独立 bash。
                supervisorScope {
                    suspend fun execute(operation: suspend () -> List<UIMessagePart>): List<UIMessagePart> {
                        currentCoroutineContext().ensureActive()
                        val task = async { operation() }
                        return try {
                            task.await()
                        } finally {
                            withContext(NonCancellable) { task.cancelAndJoin() }
                        }
                    }
                    fun bind(tool: Tool): Tool {
                        fun checkPath(args: JsonElement) {
                            if (projection != null || workspaceRemote) return
                            when (tool.workspaceIdentity?.stableId) {
                                BuiltinToolIds.WORKSPACE_READ_FILE, BuiltinToolIds.WORKSPACE_WRITE_FILE,
                                BuiltinToolIds.WORKSPACE_EDIT_FILE, BuiltinToolIds.STR_REPLACE_EDITOR -> Unit
                                else -> return
                            }
                            // 本地文件工具也可访问挂载的技能和上传目录，专家仅限工作区。
                            val path = args.jsonObject.getValue("path").jsonPrimitive.content
                            val folder = filesScope?.let { "/workspace/$it" } ?: "/workspace"
                            require((path == folder || path.startsWith("$folder/")) &&
                                ".." !in path.split('/') && '\\' !in path) { "Outside the approved workspace directory" }
                        }
                        return tool.copy(
                            execute = { args -> execute { checkPath(args); tool.execute(args) } },
                            executeWithContext = tool.executeWithContext?.let { body ->
                                { args, context -> execute { checkPath(args); body(args, context) } }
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

/** API 与受控 CLI 共用每次重取的文件视图、子工具执行守卫和每次派活独占的 bash 生命周期。 */
internal suspend fun <T> withWorkspaceSubagentTools(
    workspaceId: String,
    repository: WorkspaceRepository,
    cwd: String?,
    filesScope: String?,
    persistentBashSessionManager: WorkspacePersistentBashSessionManager?,
    bookStore: BookStore?,
    runner: WorkspaceToolRunner?,
    texts: PromptTexts,
    preset: WorkspaceSubagentPreset?,
    loadWorkspace: suspend () -> WorkspaceEntity,
    allowedStableIds: Set<String>? = null,
    block: suspend (snapshot: suspend () -> WorkspaceToolSnapshot) -> T,
): T {
    val owner = PersistentBashOwner("subagent:${Uuid.random()}")
    val grant = currentCoroutineContext()[CodemodeSubagentGrantElement]
    val review = currentCoroutineContext()[WorkRun]?.takeIf { it.task.independent }
    suspend fun snapshot() = repository.runtimeGate.withSnapshot(workspaceId) { epochs ->
        val latest = loadWorkspace()
        val allowed = WorkspaceToolEnablement.idsFor(latest.mode).filterTo(linkedSetOf()) { id ->
            preset.allowsWorkspaceTool(id) && (allowedStableIds == null || id in allowedStableIds) &&
                (grant?.allowedStableIds?.contains(id) != false)
        }
        val issued = createWorkspaceToolSnapshot(
            workspace = latest,
            workspaceRepository = repository,
            cwd = cwd,
            persistentBashSessionManager = persistentBashSessionManager,
            includeSubagent = false,
            toolRunner = runner,
            caller = WorkspaceToolCaller.SUBAGENT_CHILD,
            loadWorkspace = { loadWorkspace() },
            placeholders = builtinToolPlaceholders(cwd = cwd, workspaceName = latest.name),
            snapshotEpochs = epochs,
            exposedTargets = if (review == null) repository.executionMountTargets(latest, filesScope) else emptySet(),
            filesScope = filesScope,
            bookStore = bookStore,
            remotePath = if (latest.remoteEnabled) repository.remotePath(latest.id) else null,
            useSkillWireName = null,
            texts = texts.withToolNames { it },
            childToolIds = allowed,
        )
        if (review == null) issued else {
            val restricted = issued.forSubagent(preset, allowed, allowWrites = false)
            restricted.copy(tools = restricted.tools.map { it.reviewScope(filesScope) })
        }
    }
    try {
        return withContext(owner) { block(::snapshot) }
    } finally {
        withContext(NonCancellable) {
            persistentBashSessionManager?.closeOwner(workspaceId, owner.owner, filesScope)
        }
    }
}


internal fun Tool.reviewScope(filesScope: String?): Tool {
    val id = workspaceIdentity?.stableId
    if (id != BuiltinToolIds.WORKSPACE_READ_FILE && id != BuiltinToolIds.STR_REPLACE_EDITOR) return this
    val directory = filesScope?.let { "/workspace/$it" } ?: "/workspace"
    fun checkPath(args: JsonElement) {
        val path = args.jsonObject.getValue("path").jsonPrimitive.content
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
