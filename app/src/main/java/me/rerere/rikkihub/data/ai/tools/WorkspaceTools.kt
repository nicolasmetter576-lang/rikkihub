package me.rerere.rikkihub.data.ai.tools

import androidx.core.net.toUri
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.ai.ui.DiffMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.WorkspaceToolIdentity
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.ai.util.withImageSend
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.freehand.FreehandBashExecutor
import me.rerere.rikkihub.data.freehand.FreehandCommand
import me.rerere.rikkihub.data.model.withWorkspaceIds
import kotlin.uuid.Uuid
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.repository.WorkspaceTextWindow
import me.rerere.rikkihub.data.workspace.UpstreamCaptureTruncation
import me.rerere.rikkihub.utils.workspaceEditDiff
import me.rerere.rikkihub.data.model.GenericSubagentDefaults
import me.rerere.rikkihub.service.BackgroundShellManager
import me.rerere.rikkihub.service.BackgroundTaskAccessDeniedException
import me.rerere.rikkihub.service.BackgroundTaskLimitExceededException
import me.rerere.rikkihub.service.BackgroundTaskNotFoundException
import me.rerere.rikkihub.service.BackgroundTaskOwner
import me.rerere.rikkihub.service.FileReadCoverage
import me.rerere.rikkihub.service.WorkRun
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import me.rerere.workspace.MAX_OUTPUT_CHARS
import me.rerere.workspace.WORKSPACE_TEMP_FILE_GLOB
import me.rerere.workspace.WORKSPACE_TEMP_FILE_MAX_AGE_MINUTES
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceDeviceDirectoryGuard
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceFileReadLimitExceededException
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.workspaceTempFileName
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeExecutionElement
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeImageVaultElement
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeSubagentGrantElement
import me.rerere.rikkihub.data.db.entity.CodemodeApprovalPolicy
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import org.koin.java.KoinJavaComponent.getKoin

internal const val FREEHAND_BASH_IMPLEMENTATION_ID = "freehand_bash"

private const val SHELL_TIMEOUT_MAX_SECONDS = 600L
private val MAX_READ_FILE_BYTES = Int.MAX_VALUE.toLong()
internal const val WORKSPACE_READ_FILE_DEFAULT_MAX_CHARS = 24_000
internal const val WORKSPACE_READ_FILE_HARD_JSON_LIMIT = 30_000
internal const val CODEMODE_WORKSPACE_READ_FILE_HARD_JSON_LIMIT = 256 * 1024

val WorkspaceToolDefaultApprovals: Map<String, Boolean> = mapOf(
    "workspace_read_file" to false,
    "workspace_write_file" to false,
    "workspace_edit_file" to false,
    "workspace_shell" to false,
    BuiltinToolIds.BASH to false,
    BuiltinToolIds.SUBAGENT to false,
)

internal data class WorkspaceBackgroundContext(
    val manager: BackgroundShellManager,
    val conversationId: Uuid,
    val generation: Long,
    val bindingId: String?,
    val resolveOriginNodeId: (messageId: String?) -> Uuid? = { null },
)

fun resolveWorkspaceToolApproval(
    name: String,
    overrides: Map<String, Boolean>,
    remoteEnabled: Boolean = false,
): Boolean {
    if (name == BuiltinToolIds.WORKSPACE_SHELL_OUTPUT) return false
    return overrides[WorkspaceToolEnablement.settingId(name)] ?: when {
        remoteEnabled && (
            name == BuiltinToolIds.WORKSPACE_SHELL ||
                name == BuiltinToolIds.WORKSPACE_SHELL_KILL ||
                name == BuiltinToolIds.BASH ||
                name == BuiltinToolIds.SUBAGENT
            ) -> true
        else -> WorkspaceToolDefaultApprovals[name] ?: false
    }
}

fun resolveFreehandBashApproval(
    overrides: Map<String, Boolean>,
    remoteEnabled: Boolean = false,
): Boolean {
    val bashOverride = overrides[BuiltinToolIds.BASH]
    val shellOverride = overrides[BuiltinToolIds.WORKSPACE_SHELL]
    if (bashOverride == true || shellOverride == true) return true
    if (bashOverride != null) return bashOverride
    return resolveWorkspaceToolApproval(BuiltinToolIds.BASH, emptyMap(), remoteEnabled)
}

fun workspaceToolApprovalItemsFor(mode: WorkspaceMode): List<String> =
    WorkspaceToolEnablement.idsFor(mode)

suspend fun createWorkspaceTools(
    workspaceId: String?,
    workspaceRepository: WorkspaceRepository,
    cwd: String? = null,
    subagentHost: WorkspaceSubagentHost? = null,
    includeSubagent: Boolean = true,
    preloadedWorkspace: WorkspaceEntity? = null,
    toolRunner: WorkspaceToolRunner? = null,
    caller: WorkspaceToolCaller = WorkspaceToolCaller.PARENT,
    filesScope: String? = null,
): List<Tool> {
    if (workspaceId.isNullOrBlank()) return emptyList()
    val workspace = preloadedWorkspace ?: workspaceRepository.getById(workspaceId) ?: return emptyList()
    val remotePath = if (workspace.isSsh) workspaceRepository.remotePath(workspace.id) else null
    val sandboxCfg = if (workspace.isSandbox) workspaceRepository.sandboxConfig(workspace.id) else null
    val sandboxPublicHost = if (workspace.isSandbox) workspaceRepository.sandboxEffectivePublicHost(workspace.id) else null
    val sandboxPublicAccessEnabled = if (workspace.isSandbox) workspaceRepository.sandboxPublicAccessEnabled(workspace.id) else false
    return buildWorkspaceTools(
        workspace = workspace,
        workspaceRepository = workspaceRepository,
        cwd = cwd,
        subagentHost = subagentHost,
        includeSubagent = includeSubagent,
        toolRunner = toolRunner,
        caller = caller,
        loadWorkspace = { id -> workspaceRepository.getById(id) },
        filesScope = filesScope,
        remotePath = remotePath,
        sandboxWorkspaceDir = sandboxCfg?.normalizedWorkspaceDir(),
        sandboxEffectivePublicHost = sandboxPublicHost,
        sandboxPublicAccessEnabled = sandboxPublicAccessEnabled,
        sandboxViewToken = if (workspace.isSandbox) workspaceRepository.sandboxViewToken(workspace.id) else null,
    )
}

/**
 * 候选 → 过滤 → 守卫包装的统一装配点。
 *
 * - 每个候选在构造时填入 [Tool.workspaceIdentity]（稳定归属，不经 Override 反查）；
 * - 按 [workspace] 的 READY 状态 + 模式 + 最新 tool_enablement 过滤 schema；
 * - 过滤后的工具统一过 [Tool.withWorkspaceExecutionGuard] 包装 execute/
 *   executeWithContext 双入口（守卫先于 body 日志/metadata/bash），
 *   再由调用方（ChatToolFactory）统一 applyBuiltinOverrides。
 *
 * [workspaceRepository] 在守卫包装场景必须非空（工具 body 的真实后端）；
 * 单测可传 null 以只验证守卫拒绝路径（守卫先于 body，repo 不会解引用）。
 */
internal fun buildWorkspaceTools(
    workspace: WorkspaceEntity,
    workspaceRepository: WorkspaceRepository?,
    cwd: String? = null,
    subagentHost: WorkspaceSubagentHost? = null,
    includeSubagent: Boolean = true,
    toolRunner: WorkspaceToolRunner? = null,
    caller: WorkspaceToolCaller = WorkspaceToolCaller.PARENT,
    loadWorkspace: suspend (String) -> WorkspaceEntity?,
    subagentCatalog: SubagentCatalogSnapshot? = null,
    /** Working-directory confinement ([me.rerere.workspace.WorkspaceFilesScope]); null = whole workspace. */
    filesScope: String? = null,
    /** Raw configured remote directory path (when workspace.isSsh == true). */
    remotePath: String? = null,
    allowedStableIds: Set<String>? = null,
    backgroundContext: WorkspaceBackgroundContext? = null,
    sandboxWorkspaceDir: String? = null,
    sandboxEffectivePublicHost: String? = null,
    sandboxPublicAccessEnabled: Boolean = !sandboxEffectivePublicHost.isNullOrBlank(),
    sandboxViewToken: String? = null,
): List<Tool> {
    // schema 过滤口径与守卫一致：目录损坏（!filesReady）一个工具都不声明；未装 Linux 时文件/子代理/作品/codemode 工具正常声明，命令行工具由 hasToolBackend 过滤
    if (!workspace.filesReady) return emptyList()
    val approvalOverrides = workspace.toolApprovalOverrides()
    fun needsApproval(name: String) = resolveWorkspaceToolApproval(name, approvalOverrides, workspace.remoteEnabled)
    val remoteContext = if (workspace.isSsh) {
        me.rerere.rikkihub.data.workspace.buildRemotePromptContext(remotePath, filesScope)
    } else {
        null
    }
    val directPlaceholders = builtinToolPlaceholders(cwd = cwd, workspaceName = workspace.name)
    fun defaultDesc(stableId: String): String {
        val raw = when {
            workspace.isSandbox -> me.rerere.rikkihub.data.workspace.sandboxWorkspaceToolDescription(
                stableId = stableId,
                workspaceDir = sandboxWorkspaceDir,
                effectivePublicHost = sandboxEffectivePublicHost,
                publicAccessEnabled = sandboxPublicAccessEnabled,
            )
            remoteContext != null -> me.rerere.rikkihub.data.workspace.remoteWorkspaceToolDescription(
                stableId = stableId,
                context = remoteContext,
            )
            else -> null
        } ?: BuiltinToolCatalog.require(stableId).defaultDescription
        return interpolateToolText(raw, directPlaceholders)
    }

    val enabledIds = declaredWorkspaceToolIds(workspace).let { ids ->
        if (allowedStableIds == null) ids else ids.intersect(allowedStableIds)
    }
    // 候选身份统一取装配时刻的 per-tool epoch（runner.currentToolEpoch）；
    // activationEpoch 与守卫 admission.expectedToolEpoch 同源，防关→开旧实例复活。
    fun identityOf(stableId: String) = workspaceToolIdentity(workspace, stableId, toolRunner, sandboxViewToken)
    // 守卫身份与 Tool.workspaceIdentity 同源——候选 createXxx 的裸身份
    // （无 runner，epoch/session=0/null）一律覆写为带 runner 读数的签发身份，
    // 否则 admission.expectedToolEpoch 与 binding 检查形同虚设。
    fun guard(identity: WorkspaceToolIdentity) = { tool: Tool ->
        val reviewed = if (identity.stableId in setOf(
                BuiltinToolIds.WORKSPACE_READ_FILE, BuiltinToolIds.WORKSPACE_WRITE_FILE, BuiltinToolIds.WORKSPACE_EDIT_FILE,
                BuiltinToolIds.WORKSPACE_SHELL, BuiltinToolIds.WORKSPACE_SHELL_KILL, BuiltinToolIds.BASH,
            ) && workspaceRepository != null
        ) {
            suspend fun verify(args: JsonElement) {
                currentCoroutineContext()[ToolReview.Execution]?.check(
                    workspaceRepository, workspace, identity.stableId, args.jsonObject, filesScope, cwd,
                )
            }
            tool.copy(
                prepareApprovalMetadata = { args ->
                    val input = args as? JsonObject
                    if (input == null) null else ToolReview.capture(
                        workspaceRepository, workspace, identity.stableId, input, filesScope, cwd,
                    )?.let { JsonObject(mapOf(TOOL_REVIEW to it.display)) }
                },
                execute = { args ->
                    verify(args)
                    tool.execute(args)
                },
                executeWithContext = tool.executeWithContext?.let { execute ->
                    { args, execution ->
                        verify(args)
                        execute(args, execution)
                    }
                },
            )
        } else tool
        reviewed.withWorkspaceExecutionGuard(
            identity, loadWorkspace, toolRunner, caller, workspaceRepository = workspaceRepository, filesScope = filesScope,
        )
    }

    if (workspace.mode == WorkspaceMode.FREEHAND) {
        if (workspace.isSandbox || BuiltinToolIds.BASH !in enabledIds || workspace.isSsh && filesScope != null) return emptyList()
        val identity = identityOf(BuiltinToolIds.BASH)
        val bash = Tool(
            name = BuiltinToolIds.BASH,
            description = defaultDesc(BuiltinToolIds.BASH),
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("command", buildJsonObject {
                            put("type", "string")
                            put("description", "Command or script to run")
                        })
                        put("timeout_s", buildJsonObject {
                            put("type", "integer")
                            put("minimum", 1)
                            put("maximum", 86_400)
                            put("description", "Command timeout in seconds. Defaults to 120.")
                        })
                    },
                    required = listOf("command"),
                    additionalProperties = false,
                )
            },
            needsApproval = { resolveFreehandBashApproval(approvalOverrides, workspace.remoteEnabled) },
            executeWithContext = { args, execution ->
                val executor = checkNotNull(currentCoroutineContext()[FreehandBashExecutor]) { "此任务的 Freehand 命令环境已失效，请重新发起命令。" }
                executor.execute(workspace.id, args, execution)
            },
            execute = {
                workspaceToolUnavailableParts(
                    identity, WorkspaceToolUnavailableException.Reason.NOT_READY, "Freehand Bash is unavailable",
                )
            },
        )
        return listOf(bash.let(guard(identity)))
    }

    val allowRealAbsolutePath = remoteContext?.allowRealAbsolutePathInFileTools == true

    return buildList {
        for (id in WorkspaceToolEnablement.discoveryIds) {
            if (id in enabledIds) add(
                createDiscoveryTool(id, workspace, cwd, filesScope, workspaceRepository, needsApproval(id), allowRealAbsolutePath)
                    .let(guard(identityOf(id))),
            )
        }
        val localBackgroundContext = backgroundContext?.takeIf {
            caller != WorkspaceToolCaller.SUBAGENT_CHILD &&
                workspace.isLocal &&
                workspace.mode == WorkspaceMode.NORMAL
        }
        if (BuiltinToolIds.WORKSPACE_READ_FILE in enabledIds) {
            add(
                createReadFileTool(
                    workspace = workspace,
                    needsApproval = ::needsApproval,
                    workspaceRepository = workspaceRepository,
                    filesScope = filesScope,
                    description = defaultDesc(BuiltinToolIds.WORKSPACE_READ_FILE),
                    allowRealAbsolutePath = allowRealAbsolutePath,
                    remotePath = remotePath,
                    backgroundContext = localBackgroundContext,
                ).let(guard(identityOf(BuiltinToolIds.WORKSPACE_READ_FILE))),
            )
        }
        if (BuiltinToolIds.WORKSPACE_WRITE_FILE in enabledIds) {
            add(
                createWriteFileTool(
                    workspace = workspace,
                    needsApproval = ::needsApproval,
                    workspaceRepository = workspaceRepository,
                    filesScope = filesScope,
                    description = defaultDesc(BuiltinToolIds.WORKSPACE_WRITE_FILE),
                    allowRealAbsolutePath = allowRealAbsolutePath,
                ).let(guard(identityOf(BuiltinToolIds.WORKSPACE_WRITE_FILE))),
            )
        }
        if (BuiltinToolIds.WORKSPACE_EDIT_FILE in enabledIds) {
            add(
                createEditFileTool(
                    workspace = workspace,
                    needsApproval = ::needsApproval,
                    workspaceRepository = workspaceRepository,
                    filesScope = filesScope,
                    description = defaultDesc(BuiltinToolIds.WORKSPACE_EDIT_FILE),
                    allowRealAbsolutePath = allowRealAbsolutePath,
                    remotePath = remotePath,
                ).let(guard(identityOf(BuiltinToolIds.WORKSPACE_EDIT_FILE))),
            )
        }
        if (BuiltinToolIds.WORKSPACE_SHELL in enabledIds) {
            val shellCwd = if (workspace.isSsh) {
                cwd
            } else {
                cwd?.let(me.rerere.workspace.ssh.SshRemotePaths::stripVirtualWorkspacePrefix)
            }
            val shellBgContext = localBackgroundContext?.takeIf { workspace.shellReady }
            add(
                createShellTool(
                    workspace = workspace,
                    needsApproval = ::needsApproval,
                    workspaceRepository = workspaceRepository,
                    defaultCwd = shellCwd,
                    filesScope = filesScope,
                    description = defaultDesc(BuiltinToolIds.WORKSPACE_SHELL),
                    backgroundContext = shellBgContext,
                ).let(guard(identityOf(BuiltinToolIds.WORKSPACE_SHELL))),
            )
            if (shellBgContext != null) {
                if (BuiltinToolIds.WORKSPACE_SHELL_OUTPUT in enabledIds) {
                    add(
                        createShellOutputTool(
                            workspace = workspace,
                            filesScope = filesScope,
                            backgroundContext = shellBgContext,
                            description = defaultDesc(BuiltinToolIds.WORKSPACE_SHELL_OUTPUT),
                        ).let(guard(identityOf(BuiltinToolIds.WORKSPACE_SHELL_OUTPUT))),
                    )
                }
                if (BuiltinToolIds.WORKSPACE_SHELL_KILL in enabledIds) {
                    add(
                        createShellKillTool(
                            workspace = workspace,
                            needsApproval = ::needsApproval,
                            filesScope = filesScope,
                            backgroundContext = shellBgContext,
                            description = defaultDesc(BuiltinToolIds.WORKSPACE_SHELL_KILL),
                        ).let(guard(identityOf(BuiltinToolIds.WORKSPACE_SHELL_KILL))),
                    )
                }
            }
        }
        if (includeSubagent && subagentHost != null && BuiltinToolIds.SUBAGENT in enabledIds) {
            val catalog = subagentCatalog ?: captureSubagentCatalog(
                workspace, subagentHost,
            )
            if (!catalog.allowGeneric && catalog.available.isEmpty()) return@buildList
            add(
                createSubagentTool(
                    workspace = workspace,
                    needsApproval = ::needsApproval,
                    host = subagentHost,
                    workspaceRepository = workspaceRepository,
                    cwd = cwd,
                    toolRunner = toolRunner,
                    catalog = catalog,
                    filesScope = filesScope,
                    description = defaultDesc(BuiltinToolIds.SUBAGENT),
                ).let(guard(identityOf(BuiltinToolIds.SUBAGENT))),
            )
        }
    }
}

internal fun requireWorkspaceRepo(repo: WorkspaceRepository?): WorkspaceRepository =
    requireNotNull(repo) { "WorkspaceRepository is required for workspace tool execution" }

private val IMAGE_EXTENSIONS = setOf(
    "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "heic", "heif", "avif", "ico",
)

private fun String.isImagePath(): Boolean =
    substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

private fun createReadFileTool(
    workspace: WorkspaceEntity,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository?,
    filesScope: String?,
    description: String = BuiltinToolCatalog.require(BuiltinToolIds.WORKSPACE_READ_FILE).defaultDescription,
    allowRealAbsolutePath: Boolean = false,
    remotePath: String? = null,
    backgroundContext: WorkspaceBackgroundContext? = null,
) = Tool(
    name = BuiltinToolIds.WORKSPACE_READ_FILE,
    description = description,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(required = true, remoteEnabled = workspace.isSsh, allowRealAbsolutePath = allowRealAbsolutePath, isSandbox = workspace.isSandbox)
                put("cursor", buildJsonObject {
                    put("type", "string")
                    put("description", "Use nextCursor to continue a directory listing, or the private cursor supplied with a task lookup to page its saved result.")
                })
                put("offset", buildJsonObject {
                    put("type", "integer")
                    put("description", "Text only. Zero-based UTF-16 offset (default 0). Continue at the returned nextOffset.")
                })
                put("max_chars", buildJsonObject {
                    put("type", "integer")
                    put("description", "Text only. Positive page size in UTF-16 characters (default $WORKSPACE_READ_FILE_DEFAULT_MAX_CHARS).")
                })
            },
            required = listOf("path"),
        )
    },
    needsApproval = { needsApproval(BuiltinToolIds.WORKSPACE_READ_FILE) },
    workspaceIdentity = workspaceToolIdentity(workspace, BuiltinToolIds.WORKSPACE_READ_FILE),
    execute = {
        val repo = requireWorkspaceRepo(workspaceRepository)
        val params = it.jsonObject
        val path = repo.readPath(workspace, params, filesScope)
        if (!workspace.remoteEnabled) {
            require(!me.rerere.workspace.WorkspaceManager.isReservedFileToolPath(path)) {
                "Path is reserved and cannot be accessed by file tools: $path"
            }
        }
        val offset = params.readFileInteger("offset", minimum = 0)
        val requestedMaxChars = params.readFileInteger("max_chars", minimum = 1)
        val paginated = offset != null || requestedMaxChars != null
        val cursor = params.string("cursor")
        if (cursor?.startsWith("lookup:") == true) {
            val owner = checkNotNull(currentCoroutineContext()[WorkRun]) { "The lookup belongs to another task." }
            val saved = owner.readLookup(workspace.id, path, cursor)
            return@Tool listOf(UIMessagePart.Text(formatReadFileJson(
                path, WorkspaceTextWindow(0, saved, saved.length),
                offset?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0,
                requestedMaxChars?.coerceAtMost(WORKSPACE_READ_FILE_HARD_JSON_LIMIT.toLong())?.toInt()
                    ?: WORKSPACE_READ_FILE_DEFAULT_MAX_CHARS, allowWholeFile = false,
            )))
        }
        val bgOwnerDir = if (workspace.isLocal && backgroundContext != null) {
            backgroundContext.manager.verifiedOwnerLogDirIfPresent(
                BackgroundTaskOwner(
                    conversationId = backgroundContext.conversationId,
                    generation = backgroundContext.generation,
                    workspaceId = workspace.id,
                    workspaceName = workspace.name,
                    bindingId = backgroundContext.bindingId,
                    filesScope = filesScope,
                ),
            )
        } else null
        try {
            if (!paginated && repo.statRootfs(workspace.id, path, filesScope, backgroundLogOwnerDir = bgOwnerDir).isDirectory) {
                val text = repo.discover(workspace.id, path, filesScope, false, null, cursor, backgroundLogOwnerDir = bgOwnerDir)
                currentCoroutineContext()[WorkRun]?.observedLookup(
                    workspace, BuiltinToolIds.WORKSPACE_READ_FILE, null, filesScope, text, cursor,
                )
                return@Tool listOf(UIMessagePart.Text(text))
            }
            if (path.isImagePath()) {
                require(!paginated) { "offset and max_chars are only supported for text files" }
                repo.readImageInRootfs(workspace.id, path, filesScope)
            } else {
                val inCodemode = currentCoroutineContext()[CodemodeExecutionElement.Key] != null
                val hardLimit = if (inCodemode) CODEMODE_WORKSPACE_READ_FILE_HARD_JSON_LIMIT else WORKSPACE_READ_FILE_HARD_JSON_LIMIT
                val defaultMax = if (inCodemode) CODEMODE_WORKSPACE_READ_FILE_HARD_JSON_LIMIT else WORKSPACE_READ_FILE_DEFAULT_MAX_CHARS
                if (encodeWholeFile(path, "").length > hardLimit) {
                    readFileBudgetExceeded(path, hardLimit)
                }
                val maxChars = requestedMaxChars?.coerceAtMost(hardLimit.toLong())?.toInt()
                    ?: defaultMax
                val start = offset?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0
                val work = currentCoroutineContext()[WorkRun]
                val review = work?.takeIf { it.task.independent }
                val digest = MessageDigest.getInstance("SHA-256")
                suspend fun identity() = if (inCodemode) null else FileReadCoverage.identity(
                    repo, workspace, path, filesScope, work?.task?.conversationId,
                )
                val source = identity()
                val read = source?.let { FileReadCoverage.TextRead(start) }
                val window = repo.readRootfsTextWindow(
                    workspace.id, path, MAX_READ_FILE_BYTES, start, if (paginated) maxChars else hardLimit, filesScope, digest,
                    observe = read?.let { it::observe },
                    backgroundLogOwnerDir = bgOwnerDir,
                )
                val hash = digest.digest().toHexString()
                review?.checkReviewSource(workspace.id, path, hash)
                val json = formatReadFileJson(path, window, start, maxChars, allowWholeFile = !paginated, budget = hardLimit)
                val receipt = if (source != null && source == identity()) read?.receipt(json, window, source, hash) else null
                listOf(UIMessagePart.Text(json, metadata = receipt?.let { buildJsonObject { put("tool_result", it) } }))
            }
        } catch (e: WorkspaceFileReadLimitExceededException) {
            val latest = repo.getById(workspace.id) ?: workspace
            error(oversizedFileReadMessage(latest, path, e.bytesRead, remotePath))
        }
    },
)

private fun kotlinx.serialization.json.JsonObject.readFileInteger(name: String, minimum: Long): Long? {
    val value = this[name]?.takeUnless { it is JsonNull } ?: return null
    return (value as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= minimum }
        ?: error("$name must be a ${if (minimum == 0L) "non-negative" else "positive"} integer")
}

private fun encodeWholeFile(path: String, text: String): String = buildJsonObject {
    put("path", path)
    put("text", text)
}.toString()

internal fun formatReadFileJson(
    path: String,
    window: WorkspaceTextWindow,
    offset: Int,
    maxChars: Int,
    allowWholeFile: Boolean,
    budget: Int = WORKSPACE_READ_FILE_HARD_JSON_LIMIT,
): String {
    val (windowStart, text, totalChars) = window
    if (allowWholeFile && totalChars <= budget) {
        val whole = encodeWholeFile(path, text)
        if (whole.length <= budget) return whole
    }

    val start = offset.coerceAtMost(totalChars) - windowStart
    fun align(index: Int): Int =
        if (index > 0 && index in text.indices && text[index].isLowSurrogate() && text[index - 1].isHighSurrogate()) {
            index - 1
        } else {
            index
        }
    val safeStart = if (offset < totalChars) align(start) else start

    fun encodePage(end: Int): String = buildJsonObject {
        val nextOffset = windowStart + end
        val hasMore = nextOffset < totalChars
        put("path", path)
        put("offset", windowStart + safeStart)
        put("returnedChars", end - safeStart)
        put("totalChars", totalChars)
        put("hasMore", hasMore)
        if (hasMore) put("nextOffset", nextOffset)
        put("text", if (end == safeStart) "" else text.substring(safeStart, end))
    }.toString()

    val empty = encodePage(safeStart)
    if (empty.length > budget) readFileBudgetExceeded(path)
    if (offset >= totalChars) return empty

    val minAdvanceEnd = safeStart + Character.charCount(text.codePointAt(safeStart))
    val firstCodePoint = encodePage(minAdvanceEnd)
    if (firstCodePoint.length > budget) readFileBudgetExceeded(path)
    val initialEnd = maxOf(minAdvanceEnd, align(minOf(safeStart + maxChars, text.length)))
    if (initialEnd == minAdvanceEnd) return firstCodePoint
    // EOF omits nextOffset, so check that endpoint before searching the monotonic non-EOF range.
    val initial = encodePage(initialEnd)
    if (initial.length <= budget) return initial

    var best = firstCodePoint
    var low = minAdvanceEnd + 1
    var high = initialEnd - 1
    while (low <= high) {
        val middle = (low + high) / 2
        val candidate = encodePage(align(middle))
        if (candidate.length <= budget) {
            best = candidate
            low = middle + 1
        } else {
            high = middle - 1
        }
    }
    return best
}

private fun readFileBudgetExceeded(path: String, limit: Int = WORKSPACE_READ_FILE_HARD_JSON_LIMIT): Nothing {
    val pathPreview = path.take(120).dropLastWhile { it.isHighSurrogate() } + if (path.length > 120) "…" else ""
    error("File response cannot fit the $limit-character JSON limit for path: $pathPreview")
}

private fun createWriteFileTool(
    workspace: WorkspaceEntity,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository?,
    filesScope: String?,
    description: String = BuiltinToolCatalog.require(BuiltinToolIds.WORKSPACE_WRITE_FILE).defaultDescription,
    allowRealAbsolutePath: Boolean = false,
) = Tool(
    name = BuiltinToolIds.WORKSPACE_WRITE_FILE,
    description = description,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(required = true, remoteEnabled = workspace.isSsh, allowRealAbsolutePath = allowRealAbsolutePath, isSandbox = workspace.isSandbox)
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "UTF-8 text content to write")
                })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Whether to overwrite an existing file. Defaults to true.")
                })
            },
            required = listOf("path", "text"),
        )
    },
    // 审批只看用户配置：不再因路径位于 /workspace 之外而强制 Pending
    needsApproval = { needsApproval(BuiltinToolIds.WORKSPACE_WRITE_FILE) },
    workspaceIdentity = workspaceToolIdentity(workspace, BuiltinToolIds.WORKSPACE_WRITE_FILE),
    execute = {
        val repo = requireWorkspaceRepo(workspaceRepository)
        val params = it.jsonObject
        val path = params.absolutePath("path", remoteEnabled = workspace.isSsh, exactName = true)
        val text = params.string("text") ?: error("text is required")
        val overwrite = params["overwrite"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true
        val entry = repo.writeToolText(workspace, path, text, overwrite, filesScope)
        listOf(UIMessagePart.Text(entry.toJson().toString()))
    },
)

private fun createEditFileTool(
    workspace: WorkspaceEntity,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository?,
    filesScope: String?,
    description: String = BuiltinToolCatalog.require(BuiltinToolIds.WORKSPACE_EDIT_FILE).defaultDescription,
    allowRealAbsolutePath: Boolean = false,
    remotePath: String? = null,
) = Tool(
    name = BuiltinToolIds.WORKSPACE_EDIT_FILE,
    description = description,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(required = true, remoteEnabled = workspace.isSsh, allowRealAbsolutePath = allowRealAbsolutePath, isSandbox = workspace.isSandbox)
                put("old_text", buildJsonObject {
                    put("type", "string")
                    put("description", "Exact text to replace")
                })
                put("new_text", buildJsonObject {
                    put("type", "string")
                    put("description", "Replacement text")
                })
                put("replace_all", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Whether to replace every occurrence. Defaults to false.")
                })
            },
            required = listOf("path", "old_text", "new_text"),
        )
    },
    // 审批只看用户配置：不再因路径位于 /workspace 之外而强制 Pending
    needsApproval = { needsApproval(BuiltinToolIds.WORKSPACE_EDIT_FILE) },
    workspaceIdentity = workspaceToolIdentity(workspace, BuiltinToolIds.WORKSPACE_EDIT_FILE),
    execute = {
        val repo = requireWorkspaceRepo(workspaceRepository)
        val params = it.jsonObject
        val path = params.absolutePath("path", remoteEnabled = workspace.isSsh, exactName = true)
        if (!workspace.remoteEnabled) {
            require(!me.rerere.workspace.WorkspaceManager.isReservedFileToolPath(path)) {
                "Path is reserved and cannot be accessed by file tools: $path"
            }
        }
        val oldText = params.string("old_text") ?: error("old_text is required")
        val newText = params.string("new_text") ?: error("new_text is required")
        val replaceAll = params["replace_all"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
        require(oldText.isNotEmpty()) { "old_text must not be empty" }

        val reviewed = currentCoroutineContext()[ToolReview.Execution]?.target
        val original = reviewed?.before ?: try {
            repo.readRootfsBytesBounded(workspace.id, path, MAX_READ_FILE_BYTES, filesScope)
                .toString(Charsets.UTF_8)
        } catch (e: WorkspaceFileReadLimitExceededException) {
            val latest = repo.getById(workspace.id) ?: workspace
            error(oversizedFileReadMessage(latest, path, e.bytesRead, remotePath))
        }
        // 逐级尝试 exact -> line_trimmed -> block_anchor 替换器, 见 TextReplacers.kt
        val result = reviewed?.edit ?: try {
            replaceText(original, oldText, newText, replaceAll)
        } catch (e: IllegalArgumentException) {
            error("${e.message} (path: $path)")
        }
        val entry = repo.writeToolText(workspace, path, result.updated, overwrite = true, filesScope = filesScope)
        val diff = workspaceEditDiff(original, result.updated, entry.path)
        listOf(
            UIMessagePart.Text(
                text = buildJsonObject {
                    put("path", entry.path)
                    put("replacements", result.replacements)
                    if (result.strategy != ExactReplacer.name) put("matchStrategy", result.strategy)
                    put("sizeBytes", entry.sizeBytes)
                    put("updatedAt", entry.updatedAt)
                }.toString(),
                // diff 存入 metadata 供 UI 渲染 diff view, 不会随工具结果发送给 API
                metadata = diff?.let { d -> DiffMetadata(diff = d).toMetadata() },
            )
        )
    },
)

internal fun buildExtraFreehandShellTool(
    workspace: WorkspaceEntity,
    workspaceRepository: WorkspaceRepository?,
    toolRunner: WorkspaceToolRunner?,
    caller: WorkspaceToolCaller,
    loadWorkspace: suspend (String) -> WorkspaceEntity?,
    remotePath: String? = null,
): Tool? {
    if (workspace.mode != WorkspaceMode.FREEHAND || !workspace.filesReady || !workspace.shellReady || !workspace.isFreehandCommandEnabled()) {
        return null
    }
    val approvalOverrides = workspace.toolApprovalOverrides()
    val remoteContext = if (workspace.remoteEnabled) {
        me.rerere.rikkihub.data.workspace.buildRemotePromptContext(remotePath, null)
    } else null
    val description = interpolateToolText(
        remoteContext?.let {
            me.rerere.rikkihub.data.workspace.remoteWorkspaceToolDescription(BuiltinToolIds.WORKSPACE_SHELL, it)
        } ?: BuiltinToolCatalog.require(BuiltinToolIds.WORKSPACE_SHELL).defaultDescription,
        builtinToolPlaceholders(cwd = null, workspaceName = workspace.name),
    )
    val identity = workspaceToolIdentity(workspace, BuiltinToolIds.WORKSPACE_SHELL, toolRunner)
    val raw = createShellTool(
        workspace = workspace,
        needsApproval = { resolveFreehandBashApproval(approvalOverrides, workspace.remoteEnabled) },
        workspaceRepository = workspaceRepository,
        defaultCwd = null,
        filesScope = null,
        description = description,
    ).copy(workspaceIdentity = identity)
    val reviewed = if (workspaceRepository != null) {
        suspend fun verify(args: JsonElement) {
            currentCoroutineContext()[ToolReview.Execution]?.check(
                workspaceRepository, workspace, BuiltinToolIds.WORKSPACE_SHELL, args.jsonObject, null, null,
            )
        }
        raw.copy(
            prepareApprovalMetadata = { args ->
                val input = args as? JsonObject
                if (input == null) null else ToolReview.capture(
                    workspaceRepository, workspace, BuiltinToolIds.WORKSPACE_SHELL, input, null, null,
                )?.let { JsonObject(mapOf(TOOL_REVIEW to it.display)) }
            },
            execute = { args ->
                verify(args)
                raw.execute(args)
            },
            executeWithContext = raw.executeWithContext?.let { execute ->
                { args, execution ->
                    verify(args)
                    execute(args, execution)
                }
            },
        )
    } else raw
    return reviewed.withWorkspaceExecutionGuard(
        identity, loadWorkspace, toolRunner, caller, workspaceRepository = workspaceRepository, filesScope = null,
    )
}

internal fun adaptRoutedWorkspaceArgs(
    strippedArgs: JsonObject,
    targetTool: Tool,
    fromFreehandBash: Boolean,
): Result<JsonObject> {
    if (!fromFreehandBash || targetTool.workspaceIdentity?.stableId != BuiltinToolIds.WORKSPACE_SHELL) {
        return Result.success(strippedArgs)
    }
    val parsed = runCatching { FreehandCommand.parse(strippedArgs) }.getOrElse { return Result.failure(it) }
    val clampedTimeout = parsed.timeoutSeconds.toLong().coerceIn(1L, SHELL_TIMEOUT_MAX_SECONDS)
    return Result.success(
        buildJsonObject {
            put("command", parsed.command)
            put("timeout", clampedTimeout)
        },
    )
}

internal fun workspaceRoutingErrorParts(
    reason: String,
    message: String,
    allowedLabels: Collection<String>,
): List<UIMessagePart> = listOf(
    UIMessagePart.Text(
        buildJsonObject {
            put("status", "invalid_arguments")
            put("reason", reason)
            put("error", message)
            if (allowedLabels.isNotEmpty()) {
                put("valid_workspaces", buildJsonArray { allowedLabels.forEach { add(it) } })
            }
        }.toString(),
    ),
)

/**
 * 将多个工作区的同 wire 名工具合并为单条多区声明：
 * - Schema 注入必填字符串 `workspace`（枚举严格限定为本工具可执行目标标签）；
 * - 路由按完整字符串精确查表（不切 `#`、不猜主区），剥离 `workspace` 后直调目标原 Tool 的
 *   `needsApproval` / `prepareApprovalMetadata` / `executeWithContext` / `execute`；
 * - 缺失/未知/越权标签零副作用并显性返回可选值列表。
 */
internal fun buildRoutedMultiWorkspaceTool(
    wireName: String,
    baseTool: Tool,
    targetsByLabel: Map<String, Tool>,
    fromFreehandBash: Boolean = false,
): Tool {
    require(targetsByLabel.isNotEmpty())
    val labels = targetsByLabel.keys.toList()

    fun resolve(args: JsonElement): Pair<Tool, JsonObject>? {
        val obj = args as? JsonObject ?: return null
        val label = (obj[WORKSPACE_ROUTED_PARAM] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val target = targetsByLabel[label] ?: return null
        val stripped = JsonObject(obj - WORKSPACE_ROUTED_PARAM)
        val adapted = adaptRoutedWorkspaceArgs(stripped, target, fromFreehandBash).getOrNull() ?: return null
        return target to adapted
    }

    fun routingRejection(args: JsonElement): List<UIMessagePart> {
        val obj = args as? JsonObject
        val raw = (obj?.get(WORKSPACE_ROUTED_PARAM) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
        return when {
            raw.isNullOrEmpty() -> workspaceRoutingErrorParts(
                "WORKSPACE_REQUIRED",
                "Missing required parameter '$WORKSPACE_ROUTED_PARAM' for tool '$wireName'. Valid values: ${labels.joinToString(", ")}",
                labels,
            )
            raw !in targetsByLabel -> workspaceRoutingErrorParts(
                "WORKSPACE_INVALID",
                "Unknown or unauthorized workspace '$raw' for tool '$wireName'. Valid values: ${labels.joinToString(", ")}",
                labels,
            )
            else -> {
                val stripped = JsonObject(obj - WORKSPACE_ROUTED_PARAM)
                val err = adaptRoutedWorkspaceArgs(stripped, targetsByLabel.getValue(raw), fromFreehandBash).exceptionOrNull()
                workspaceRoutingErrorParts(
                    "INVALID_ARGUMENTS",
                    err?.message ?: "Invalid arguments for tool '$wireName'",
                    labels,
                )
            }
        }
    }

    return baseTool.copy(
        name = wireName,
        parameters = {
            val baseSchema = baseTool.parameters() as? InputSchema.Obj
            val baseProps = baseSchema?.properties ?: JsonObject(emptyMap())
            val backgroundLabels = if (!fromFreehandBash) {
                targetsByLabel.entries.mapNotNull { (label, target) ->
                    val targetProps = (target.parameters() as? InputSchema.Obj)?.properties
                    if (targetProps != null && "run_in_background" in targetProps) label else null
                }
            } else emptyList()
            val bgProp = if (backgroundLabels.isNotEmpty()) {
                targetsByLabel.getValue(backgroundLabels.first()).parameters()
                    .let { (it as? InputSchema.Obj)?.properties?.get("run_in_background") as? JsonObject }
            } else null
            val mergedProps = buildJsonObject {
                put(WORKSPACE_ROUTED_PARAM, buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { labels.forEach { add(it) } })
                    put("description", "Required target workspace identifier (exact match, e.g. '${labels.first()}').")
                })
                baseProps.forEach { (k, v) ->
                    if (k != WORKSPACE_ROUTED_PARAM && k != "run_in_background") put(k, v)
                }
                if (bgProp != null) {
                    val baseDesc = (bgProp["description"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val supportSuffix = " Only supported in: ${backgroundLabels.joinToString(", ")}."
                    put("run_in_background", buildJsonObject {
                        bgProp.forEach { (bk, bv) ->
                            if (bk != "description") put(bk, bv)
                        }
                        put("description", baseDesc + supportSuffix)
                    })
                }
            }
            val mergedRequired = (listOf(WORKSPACE_ROUTED_PARAM) + baseSchema?.required.orEmpty()).distinct()
            InputSchema.Obj(
                properties = mergedProps,
                required = mergedRequired,
                additionalProperties = baseSchema?.additionalProperties,
            )
        },
        needsApproval = { args ->
            val (target, targetArgs) = resolve(args) ?: return@copy false
            target.needsApproval(targetArgs)
        },
        prepareApprovalMetadata = { args ->
            val (target, targetArgs) = resolve(args) ?: return@copy null
            target.prepareApprovalMetadata?.invoke(targetArgs)
        },
        execute = { args ->
            val (target, targetArgs) = resolve(args) ?: return@copy routingRejection(args)
            target.execute(targetArgs)
        },
        executeWithContext = { args, ctx ->
            val (target, targetArgs) = resolve(args) ?: return@copy routingRejection(args)
            target.executeWithContext?.invoke(targetArgs, ctx) ?: target.execute(targetArgs)
        },
    )
}

private fun isEligibleMultiSubagentTarget(bound: BoundWorkspace): Boolean {
    val entity = bound.slice.workspaceEntity ?: return false
    if (!entity.filesReady || entity.mode == WorkspaceMode.FREEHAND) return false
    if (!bound.isPrimary && !entity.isToolEnabled(BuiltinToolIds.SUBAGENT)) return false
    return true
}

private fun targetSubagentRequiresApproval(
    target: WorkspaceEntity,
    defaults: GenericSubagentDefaults,
): Boolean =
    defaults.requireApproval ||
        resolveWorkspaceToolApproval(
            BuiltinToolIds.SUBAGENT,
            target.toolApprovalOverrides(),
            target.remoteEnabled,
        ) ||
        (target.effectiveCodemodeMode == CodemodeMode.ONLY &&
            target.resolvedCodemodeApproval == CodemodeApprovalPolicy.ALWAYS)

internal fun createGenericSubagentTool(
    host: WorkspaceSubagentHost,
    defaults: GenericSubagentDefaults,
    workspace: WorkspaceEntity? = null,
    repository: WorkspaceRepository? = null,
    filesScope: String? = null,
    boundWorkspaces: List<BoundWorkspace> = emptyList(),
): Tool {
    val isMulti = boundWorkspaces.size >= 2
    val multiLabels = if (isMulti) {
        boundWorkspaces.filter { it.isPrimary || isEligibleMultiSubagentTarget(it) }.map { it.label }
    } else null

    fun resolveRequestedLabel(args: JsonElement): String? =
        ((args as? JsonObject)?.get(WORKSPACE_ROUTED_PARAM) as? JsonPrimitive)
            ?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

    fun resolveSelectedBound(args: JsonElement): BoundWorkspace? {
        if (!isMulti) return null
        val rawLabel = resolveRequestedLabel(args) ?: return boundWorkspaces.first()
        return boundWorkspaces.firstOrNull { it.label == rawLabel }
    }

    suspend fun dispatch(args: JsonElement, progress: ToolExecutionContext?): List<UIMessagePart> {
        if (!host.allowGeneric || !host.dispatchCurrent()) {
            return failParts("unavailable", "Subagent dispatch is unavailable.", null, progress)
        }
        val selectedBound = if (isMulti) {
            val rawLabel = resolveRequestedLabel(args)
            if (rawLabel == null) {
                boundWorkspaces.first()
            } else {
                boundWorkspaces.firstOrNull { it.label == rawLabel }
                    ?: return failParts(
                        "unavailable",
                        "Workspace '$rawLabel' is not in this conversation's bound workspaces. Valid values: ${multiLabels.orEmpty().joinToString(", ")}",
                        null,
                        progress,
                    )
            }
        } else null
        val targetWorkspace = if (selectedBound != null) selectedBound.slice.workspaceEntity else workspace
        if (selectedBound != null && targetWorkspace != null) {
            if (targetWorkspace.mode == WorkspaceMode.FREEHAND) {
                return failParts(
                    "unavailable",
                    "Subagent dispatch is not supported for Freehand workspace '${selectedBound.label}'.",
                    null,
                    progress,
                )
            }
            if (!selectedBound.isPrimary && !targetWorkspace.isToolEnabled(BuiltinToolIds.SUBAGENT)) {
                return failParts(
                    "unavailable",
                    "Subagent dispatch is disabled for workspace '${selectedBound.label}'.",
                    null,
                    progress,
                )
            }
        }
        val targetCwd = if (selectedBound != null && !selectedBound.isPrimary) null else host.cwd
        val targetScope = if (selectedBound != null && !selectedBound.isPrimary) null else filesScope
        val childArgs = if (args is JsonObject && WORKSPACE_ROUTED_PARAM in args) {
            JsonObject(args - WORKSPACE_ROUTED_PARAM)
        } else args
        val overrides = host.settingsStore.settingsFlow.value.toolOverrides
        suspend fun run(snapshot: (suspend () -> WorkspaceToolSnapshot)? = null): List<UIMessagePart> {
            val childAssistant = if (snapshot == null || targetWorkspace == null) {
                host.parentAssistant.withWorkspace(null)
            } else {
                val targetUuid = Uuid.parseOrNull(targetWorkspace.id)
                if (targetUuid != null) host.parentAssistant.withWorkspaceIds(listOf(targetUuid))
                else host.parentAssistant.withWorkspace(null)
            }
            return WorkspaceSubagentRunner(
                host.generationHandler, host.settingsStore, host.reminderTransformer, host.context,
            ).run(
                parentConversationId = host.conversationId,
                approveWorkspace = host.approveWorkspace,
                parentAssistant = childAssistant,
                parentModel = host.parentModel,
                cwd = if (snapshot == null) null else targetCwd,
                childToolSnapshotProvider = snapshot,
                allowContext = defaults.allowContext,
                subagentModelId = defaults.modelId,
                subagentCliEffort = defaults.cliEffort,
                args = childArgs,
                childTools = emptyList(),
                toolContext = progress,
                texts = host.texts.withToolNames { BuiltinToolCatalog[it]?.resolvedName(overrides) },
                workerTools = host.workerTools,
                additionalTools = { host.externalTools?.invoke(defaults, null).orEmpty() },
                dispatchCurrent = host.dispatchCurrent,
            )
        }
        if (targetWorkspace == null || repository == null || !targetWorkspace.filesReady) {
            if (selectedBound != null && !selectedBound.isPrimary && (targetWorkspace == null || !targetWorkspace.filesReady)) {
                return failParts("unavailable", "Selected workspace '${selectedBound.label}' is unavailable.", null, progress)
            }
            return run()
        }
        return withWorkspaceSubagentTools(
            targetWorkspace.id, repository, targetCwd, targetScope, WorkspaceGateToolRunner(repository.runtimeGate),
            host.texts, null, loadWorkspace = {
                val current = checkNotNull(repository.getById(targetWorkspace.id))
                check(
                    host.dispatchCurrent() &&
                        current.root == targetWorkspace.root &&
                        current.mode == targetWorkspace.mode &&
                        current.mode != WorkspaceMode.FREEHAND &&
                        (selectedBound == null || selectedBound.isPrimary || current.isToolEnabled(BuiltinToolIds.SUBAGENT))
                )
                current
            },
            context = host.context, overrides = overrides, conversationId = host.conversationId,
            approveScript = { input -> host.approveWorkspace?.invoke("General", BuiltinToolIds.CODEMODE, input) == true },
        ) { run(it) }
    }
    return Tool(
        name = BuiltinToolIds.SUBAGENT,
        description = "Delegate a task with the relevant context. The worker can use tools available in the current workspace when its model supports them. It does not inherit the full chat.",
        parameters = {
            subagentParameters(
                defaults.allowContext,
                withoutWorkspace = workspace == null && boundWorkspaces.isEmpty(),
                managed = host.workerTools != null,
                workspaceLabels = multiLabels,
            )
        },
        needsApproval = { args ->
            if (isMulti) {
                val selected = resolveSelectedBound(args)
                val targetEntity = selected?.slice?.workspaceEntity
                if (selected == null || targetEntity == null || !isEligibleMultiSubagentTarget(selected)) {
                    false
                } else {
                    targetSubagentRequiresApproval(targetEntity, defaults)
                }
            } else {
                defaults.requireApproval ||
                    (workspace != null &&
                        workspace.effectiveCodemodeMode == CodemodeMode.ONLY &&
                        workspace.resolvedCodemodeApproval == CodemodeApprovalPolicy.ALWAYS)
            }
        },
        execute = { dispatch(it, null) },
        executeWithContext = ::dispatch,
    )
}

/**
 * 多工作区下为已有主区 `subagent` 工具注入可选 `workspace` 参数：
 * - 缺省或等于主区标签时，剥离 `workspace` 后直调原主区工具（保持预设目录、审批与执行语义完全一致）；
 * - 显式指定附加区标签时，仅在当前快照获授列表内放行，并为子代理构造只含该单区的切片与单区助手副本，绝不透传整组工作区。
 */
internal fun wrapLegacySubagentForMultiWorkspace(
    primaryTool: Tool,
    host: WorkspaceSubagentHost,
    defaults: GenericSubagentDefaults,
    repository: WorkspaceRepository,
    boundWorkspaces: List<BoundWorkspace>,
): Tool {
    if (boundWorkspaces.size < 2) return primaryTool
    val eligibleLabels = boundWorkspaces.filter { it.isPrimary || isEligibleMultiSubagentTarget(it) }.map { it.label }
    val primaryLabel = boundWorkspaces.first().label
    val genericDelegate = createGenericSubagentTool(
        host = host,
        defaults = defaults,
        workspace = boundWorkspaces.first().slice.workspaceEntity,
        repository = repository,
        filesScope = boundWorkspaces.first().slice.capabilities.filesScope,
        boundWorkspaces = boundWorkspaces,
    )

    fun resolveRequestedLabel(args: JsonElement): String? =
        ((args as? JsonObject)?.get(WORKSPACE_ROUTED_PARAM) as? JsonPrimitive)
            ?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

    fun stripped(args: JsonElement): JsonElement =
        if (args is JsonObject && WORKSPACE_ROUTED_PARAM in args) JsonObject(args - WORKSPACE_ROUTED_PARAM) else args

    suspend fun dispatch(args: JsonElement, ctx: ToolExecutionContext?): List<UIMessagePart> {
        val requested = resolveRequestedLabel(args)
        if (requested == null || requested == primaryLabel) {
            val clean = stripped(args)
            return if (ctx != null) primaryTool.executeWithContext?.invoke(clean, ctx) ?: primaryTool.execute(clean)
            else primaryTool.execute(clean)
        }
        val target = boundWorkspaces.firstOrNull { it.label == requested }
            ?: return workspaceRoutingErrorParts(
                "WORKSPACE_INVALID",
                "Workspace '$requested' is not bound in this conversation. Valid values: ${eligibleLabels.joinToString(", ")}",
                eligibleLabels,
            )
        val targetEntity = target.slice.workspaceEntity
        if (targetEntity == null || !targetEntity.filesReady) {
            return failParts("unavailable", "Selected workspace '${target.label}' is unavailable.", null, ctx)
        }
        if (targetEntity.mode == WorkspaceMode.FREEHAND) {
            return failParts(
                "unavailable",
                "Subagent dispatch is not supported for Freehand workspace '${target.label}'.",
                null,
                ctx,
            )
        }
        if (!targetEntity.isToolEnabled(BuiltinToolIds.SUBAGENT)) {
            return failParts(
                "unavailable",
                "Subagent dispatch is disabled for workspace '${target.label}'.",
                null,
                ctx,
            )
        }
        val agent = (args as? JsonObject)?.subagentString("agent") ?: WorkspaceSubagentPresets.DEFAULT_AGENT
        if (agent != WorkspaceSubagentPresets.DEFAULT_AGENT) {
            return failParts(
                "unavailable",
                "Named workspace presets only belong to the primary workspace ('$primaryLabel'). Use agent='default' when delegating to '${target.label}'.",
                null,
                ctx,
            )
        }
        return if (ctx != null) genericDelegate.executeWithContext?.invoke(args, ctx) ?: genericDelegate.execute(args)
        else genericDelegate.execute(args)
    }

    return primaryTool.copy(
        parameters = {
            val baseSchema = primaryTool.parameters() as? InputSchema.Obj
            val baseProps = baseSchema?.properties ?: JsonObject(emptyMap())
            val mergedProps = buildJsonObject {
                put(WORKSPACE_ROUTED_PARAM, buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { eligibleLabels.forEach { add(it) } })
                    put(
                        "description",
                        "Optional target workspace identifier for this subagent. Defaults to the primary workspace ($primaryLabel). The subagent only sees this single workspace.",
                    )
                })
                baseProps.forEach { (k, v) -> if (k != WORKSPACE_ROUTED_PARAM) put(k, v) }
            }
            InputSchema.Obj(
                properties = mergedProps,
                required = baseSchema?.required.orEmpty(),
                additionalProperties = baseSchema?.additionalProperties,
            )
        },
        needsApproval = { args ->
            val requested = resolveRequestedLabel(args)
            if (requested == null || requested == primaryLabel) {
                primaryTool.needsApproval(stripped(args))
            } else {
                val target = boundWorkspaces.firstOrNull { it.label == requested }
                val targetEntity = target?.slice?.workspaceEntity
                if (target == null || targetEntity == null || !isEligibleMultiSubagentTarget(target)) {
                    false
                } else {
                    targetSubagentRequiresApproval(targetEntity, defaults)
                }
            }
        },
        execute = { args -> dispatch(args, null) },
        executeWithContext = ::dispatch,
    )
}

private fun JsonElement.requestsGenericSubagent(): Boolean =
    ((this as? JsonObject)?.subagentString("agent") ?: WorkspaceSubagentPresets.DEFAULT_AGENT) ==
        WorkspaceSubagentPresets.DEFAULT_AGENT

private fun createSubagentTool(
    workspace: WorkspaceEntity,
    needsApproval: (String) -> Boolean,
    host: WorkspaceSubagentHost,
    workspaceRepository: WorkspaceRepository?,
    cwd: String?,
    toolRunner: WorkspaceToolRunner?,
    catalog: SubagentCatalogSnapshot,
    filesScope: String?,
    description: String = BuiltinToolCatalog.require(BuiltinToolIds.SUBAGENT).defaultDescription,
) = Tool(
    name = BuiltinToolIds.SUBAGENT,
    description = description,
    parameters = {
        val acceptContext = catalog.allowGeneric && catalog.genericDefaults.allowContext ||
            catalog.allowContext && catalog.available.any { it.acceptContext }
        subagentParameters(acceptContext, catalog.available, catalog.allowGeneric, managed = host.workerTools != null)
    },
    needsApproval = { args ->
        needsApproval(BuiltinToolIds.SUBAGENT) ||
            (catalog.allowGeneric && args.requestsGenericSubagent() && catalog.genericDefaults.requireApproval)
    },
    workspaceIdentity = workspaceToolIdentity(workspace, BuiltinToolIds.SUBAGENT),
    execute = { args ->
        dispatchSubagent(
            host, workspace, workspaceRepository, cwd,
            toolRunner, null, args, catalog, filesScope,
        )
    },
    // 有上下文时发布实时进度 metadata (running -> 终态), 卡片可点开读工作过程
    executeWithContext = { args, toolContext ->
        dispatchSubagent(
            host, workspace, workspaceRepository, cwd,
            toolRunner, toolContext, args, catalog, filesScope,
        )
    },
)

private suspend fun dispatchSubagent(
    host: WorkspaceSubagentHost,
    workspace: WorkspaceEntity,
    workspaceRepository: WorkspaceRepository?,
    cwd: String?,
    toolRunner: WorkspaceToolRunner?,
    toolContext: ToolExecutionContext?,
    args: JsonElement,
    catalog: SubagentCatalogSnapshot,
    filesScope: String?,
): List<UIMessagePart> {
    // Selection, context policy and model availability precede child mounting, runner/log/metadata.
    val allowContext = if (args.requestsGenericSubagent()) catalog.genericDefaults.allowContext else catalog.allowContext
    val parsed = parseSubagentArgs(args, allowContext)
    if (parsed is SubagentParseResult.Fail) return failParts(parsed.status, parsed.message, null)
    val request = (parsed as SubagentParseResult.Ok).args
    if (!host.dispatchCurrent() || !catalog.allowGeneric && request.agent == WorkspaceSubagentPresets.DEFAULT_AGENT) {
        return failParts("unavailable", "Subagent dispatch is unavailable.", request.description, toolContext)
    }
    val preset = if (request.agent == WorkspaceSubagentPresets.DEFAULT_AGENT) null else {
        catalog.available.firstOrNull { it.key == request.agent }
            ?: return failParts("unavailable", "Selected subagent preset is unavailable", request.description)
    }
    if (preset != null && args is JsonObject && "context" in args &&
        (!catalog.allowContext || !preset.acceptContext)) {
        return failParts("error", "Context is not allowed for this subagent preset", request.description)
    }
    if (preset != null && availableSubagentPresetModel(host.settingsStore.settingsFlow.value,
        host.parentModel, catalog.workspaceModelId, preset, requiresTools = false) == null) {
        return failParts("model_unavailable", "Selected preset model or configuration is unavailable", request.description)
    }
    val repo = requireWorkspaceRepo(workspaceRepository)
    val sandboxToken = if (workspace.isSandbox) repo.sandboxViewToken(workspace.id) else null
    val authorization = workspaceToolIdentity(workspace, BuiltinToolIds.SUBAGENT, toolRunner, sandboxToken)
    val grant = currentCoroutineContext()[CodemodeSubagentGrantElement]
    suspend fun loadCurrent(): WorkspaceEntity {
        val latest = repo.getById(workspace.id)
            ?: throw WorkspaceToolUnavailableException(authorization, WorkspaceToolUnavailableException.Reason.WORKSPACE_MISSING)
        // 在途任务沿用已签发的角色和模型。授权一旦收窄，旧实例即使在开关重开后也不可复活。
        if (!host.dispatchCurrent() ||
            toolRunner != null && toolRunner.currentToolEpoch(workspace.id, BuiltinToolIds.SUBAGENT) != authorization.activationEpoch ||
            !latest.isToolEnabled(BuiltinToolIds.SUBAGENT) ||
            (request.context != null && !latest.subagentAllowContext) ||
            (grant == null && latest.effectiveCodemodeMode == CodemodeMode.ONLY) ||
            (grant != null && !grant.isCurrent(latest)) ||
            (preset != null && WorkspaceSubagentPresets.tryParse(latest.subagentPresets).orEmpty().none {
                it.id == preset.id && it.libraryPresetId == preset.libraryPresetId && it.enabled &&
                    it.builtinKind == null && it.capabilities.containsAll(preset.capabilities) &&
                    (request.context == null || it.acceptContext)
            })
        ) throw WorkspaceToolUnavailableException(authorization, WorkspaceToolUnavailableException.Reason.GATE_DENIED)
        return latest
    }
    val overrides = host.settingsStore.settingsFlow.value.toolOverrides
        return withWorkspaceSubagentTools(
            workspace.id, repo, cwd, filesScope, toolRunner, host.texts, preset, ::loadCurrent,
            context = host.context, overrides = overrides, conversationId = host.conversationId,
            approveScript = { input -> host.approveWorkspace?.invoke(preset?.name ?: "General", BuiltinToolIds.CODEMODE, input) == true },
        ) { snapshot ->
            val singleWorkspaceAssistant = Uuid.parseOrNull(workspace.id)?.let {
                host.parentAssistant.withWorkspaceIds(listOf(it))
            } ?: host.parentAssistant
            WorkspaceSubagentRunner(
                generationHandler = host.generationHandler,
                settingsStore = host.settingsStore,
                reminderTransformer = host.reminderTransformer,
                context = host.context,
            ).run(
                parentConversationId = host.conversationId,
                approveWorkspace = host.approveWorkspace,
                parentAssistant = singleWorkspaceAssistant,
                parentModel = host.parentModel,
                cwd = cwd,
                allowContext = allowContext,
                subagentModelId = if (preset == null) catalog.genericDefaults.modelId else catalog.workspaceModelId,
                subagentCliEffort = catalog.genericDefaults.cliEffort,
                args = args,
                texts = host.texts.withToolNames { BuiltinToolCatalog[it]?.resolvedName(overrides) },
                childTools = emptyList(),
                toolContext = toolContext,
                childToolSnapshotProvider = snapshot,
                preset = preset,
                workerTools = host.workerTools,
                additionalTools = { host.externalTools?.invoke(catalog.genericDefaults, preset).orEmpty() },
                dispatchCurrent = host.dispatchCurrent,
            )
        }
}

private fun buildBackgroundOwner(
    backgroundContext: WorkspaceBackgroundContext,
    workspace: WorkspaceEntity,
    filesScope: String?,
    toolContext: ToolExecutionContext?,
): BackgroundTaskOwner {
    val msgId = toolContext?.messageId
    val parsedMessageId = msgId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
    val callId = toolContext?.toolCallId?.takeIf { it.isNotBlank() }
    val launchOpId = if (callId != null) {
        "${backgroundContext.conversationId}:${msgId ?: "msg"}:$callId"
    } else null
    return BackgroundTaskOwner(
        conversationId = backgroundContext.conversationId,
        generation = backgroundContext.generation,
        workspaceId = workspace.id,
        workspaceName = workspace.name,
        bindingId = backgroundContext.bindingId,
        filesScope = filesScope,
        originNodeId = backgroundContext.resolveOriginNodeId(msgId),
        originMessageId = parsedMessageId,
        toolCallId = callId,
        launchOperationId = launchOpId,
    )
}

private fun parseRunInBackgroundArg(params: JsonObject): Boolean {
    val element = params["run_in_background"]?.takeUnless { it is JsonNull } ?: return false
    val primitive = element as? JsonPrimitive
        ?: throw IllegalArgumentException("run_in_background must be a boolean")
    return primitive.content.toBooleanStrictOrNull()
        ?: throw IllegalArgumentException("run_in_background must be a boolean")
}

private fun createShellTool(
    workspace: WorkspaceEntity,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository?,
    defaultCwd: String? = null,
    filesScope: String? = null,
    description: String = BuiltinToolCatalog.require(BuiltinToolIds.WORKSPACE_SHELL).defaultDescription,
    backgroundContext: WorkspaceBackgroundContext? = null,
): Tool {
    val supportsBackground = backgroundContext != null &&
        workspace.isLocal &&
        workspace.mode == WorkspaceMode.NORMAL &&
        workspace.shellReady

    suspend fun runShell(args: JsonElement, toolContext: ToolExecutionContext?): List<UIMessagePart> {
        val repo = requireWorkspaceRepo(workspaceRepository)
        val params = args.jsonObject
        val command = params.string("command") ?: error("command is required")
        val rawCwd = params.string("cwd") ?: defaultCwd.orEmpty()
        val cwd = if (workspace.isSsh) rawCwd else me.rerere.workspace.ssh.SshRemotePaths.stripVirtualWorkspacePrefix(rawCwd)
        val runInBackground = parseRunInBackgroundArg(params)
        if (runInBackground) {
            if (!supportsBackground || backgroundContext == null) {
                return listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("status", "unsupported")
                            put("error", "run_in_background is only supported in local normal workspaces in the main chat; command was not executed.")
                        }.toString(),
                    ),
                )
            }
            val owner = buildBackgroundOwner(backgroundContext, workspace, filesScope, toolContext)
            return try {
                val started = backgroundContext.manager.start(owner = owner, command = command, cwd = cwd)
                val task = started.task
                listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("taskId", task.taskId)
                            put("logPath", task.logPath)
                            put("status", task.status.wireName)
                            put("workspaceId", task.workspaceId)
                            if (task.workspaceName.isNotBlank()) put("workspaceName", task.workspaceName)
                            if (started.deduplicated) put("deduplicated", true)
                            put("note", "Prefer workspace_shell_output to read incremental output; you will be notified automatically when it exits.")
                        }.toString(),
                    ),
                )
            } catch (e: BackgroundTaskLimitExceededException) {
                listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("status", "limit_exceeded")
                            put("limit", e.limit)
                            put("error", e.message ?: "Maximum concurrent background commands reached (${e.limit}). Stop an existing task or wait for one to finish.")
                        }.toString(),
                    ),
                )
            }
        }
        val timeoutMillis = params.string("timeout")?.toLongOrNull()
            ?.coerceIn(1L, SHELL_TIMEOUT_MAX_SECONDS)
            ?.times(1_000L)
            ?: WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS
        val bgOwnerDir = if (supportsBackground && backgroundContext != null) {
            backgroundContext.manager.verifiedOwnerLogDirIfPresent(
                buildBackgroundOwner(backgroundContext, workspace, filesScope, toolContext),
            )
        } else null
        val result = repo.executeCommand(
            id = workspace.id,
            command = command,
            cwd = cwd,
            timeoutMillis = timeoutMillis,
            filesScope = filesScope,
            backgroundLogOwnerDir = bgOwnerDir,
        )
        val output = formatShellResult(result)
        currentCoroutineContext()[WorkRun]?.observedLookup(
            workspace, BuiltinToolIds.WORKSPACE_SHELL, cwd, filesScope, output.text, command = command,
        )
        return listOf(output)
    }

    return Tool(
        name = BuiltinToolIds.WORKSPACE_SHELL,
        description = description,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("command", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            when {
                                workspace.isSandbox -> "POSIX shell command to run in the cloud sandbox"
                                workspace.isSsh -> "Shell command to run on the remote computer"
                                else -> "Shell command to run"
                            },
                        )
                    })
                    put("description", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "Clear, concise description of what this command does in active voice, usually 5-10 words, " +
                                "written in the user's language. It is shown to the user in place of the raw command.",
                        )
                    })
                    put("cwd", buildJsonObject {
                        put("type", "string")
                        val baseLabel = when {
                            workspace.isSandbox -> "sandbox workspace directory"
                            workspace.isSsh -> "connected remote directory"
                            else -> "workspace files root"
                        }
                        val displayDefault = defaultCwd?.let { me.rerere.workspace.ssh.SshRemotePaths.stripVirtualWorkspacePrefix(it) }
                        put(
                            "description",
                            if (!displayDefault.isNullOrBlank()) {
                                "Working directory relative to the $baseLabel. Defaults to '$displayDefault'."
                            } else {
                                "Working directory relative to the $baseLabel. Defaults to root."
                            },
                        )
                    })
                    put("timeout", buildJsonObject {
                        put("type", "integer")
                        put(
                            "description",
                            buildString {
                                append("Command timeout in seconds. Defaults to 30, max $SHELL_TIMEOUT_MAX_SECONDS.")
                                if (supportsBackground) append(" Ignored when run_in_background is true.")
                            },
                        )
                    })
                    if (supportsBackground) {
                        put("run_in_background", buildJsonObject {
                            put("type", "boolean")
                            put(
                                "description",
                                "Start the command in the background and return a taskId and logPath immediately instead of waiting. " +
                                    "You are notified automatically when it exits, so do not busy-poll. " +
                                    "Use workspace_shell_output to read output early and workspace_shell_kill to stop it. Defaults to false.",
                            )
                        })
                    }
                },
                required = listOf("command"),
            )
        },
        needsApproval = { needsApproval(BuiltinToolIds.WORKSPACE_SHELL) },
        workspaceIdentity = workspaceToolIdentity(workspace, BuiltinToolIds.WORKSPACE_SHELL),
        execute = { runShell(it, null) },
        executeWithContext = { args, ctx -> runShell(args, ctx) },
    )
}

private fun createShellOutputTool(
    workspace: WorkspaceEntity,
    filesScope: String?,
    backgroundContext: WorkspaceBackgroundContext,
    description: String = BuiltinToolCatalog.require(BuiltinToolIds.WORKSPACE_SHELL_OUTPUT).defaultDescription,
): Tool {
    suspend fun runRead(args: JsonElement, toolContext: ToolExecutionContext?): List<UIMessagePart> {
        val params = args.jsonObject
        val taskId = params.string("task_id")?.trim()?.takeIf { it.isNotEmpty() }
            ?: error("task_id is required")
        val waitSec = (params.string("wait")?.toLongOrNull() ?: 0L)
            .coerceIn(0L, SHELL_TIMEOUT_MAX_SECONDS)
        val owner = buildBackgroundOwner(backgroundContext, workspace, filesScope, toolContext)
        return try {
            val result = backgroundContext.manager.readOutput(
                owner = owner,
                taskId = taskId,
                waitMillis = waitSec * 1_000L,
            )
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("taskId", result.task.taskId)
                        put("status", result.task.status.wireName)
                        result.task.exitCode?.let { put("exitCode", it) }
                        put("output", result.output)
                        put("nextOffset", result.nextOffset)
                        put("skippedBytes", result.skippedBytes)
                        put("logPath", result.task.logPath)
                        put("logTruncated", result.logTruncated)
                        put("droppedBytes", result.droppedBytes)
                        result.truncationNotice?.let { put("truncationNotice", it) }
                        result.task.stillAlivePid?.let { put("stillAlivePid", it) }
                        if (result.skippedBytes > 0L) {
                            put("note", "Earlier output (${result.skippedBytes} bytes) was skipped. Full log is at ${result.task.logPath}.")
                        }
                    }.toString(),
                ),
            )
        } catch (e: BackgroundTaskNotFoundException) {
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("status", "not_found")
                        put("error", e.message ?: "Background task not found: $taskId")
                    }.toString(),
                ),
            )
        } catch (e: BackgroundTaskAccessDeniedException) {
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("status", "access_denied")
                        put("error", e.message ?: "Access denied for background task: $taskId")
                    }.toString(),
                ),
            )
        }
    }

    return Tool(
        name = BuiltinToolIds.WORKSPACE_SHELL_OUTPUT,
        description = description,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("task_id", buildJsonObject {
                        put("type", "string")
                        put("description", "Task id returned by workspace_shell with run_in_background=true.")
                    })
                    put("wait", buildJsonObject {
                        put("type", "integer")
                        put(
                            "description",
                            "Optional seconds to wait for new output or exit before returning. Defaults to 0 (return immediately), max $SHELL_TIMEOUT_MAX_SECONDS.",
                        )
                    })
                },
                required = listOf("task_id"),
            )
        },
        needsApproval = { false },
        workspaceIdentity = workspaceToolIdentity(workspace, BuiltinToolIds.WORKSPACE_SHELL_OUTPUT),
        execute = { runRead(it, null) },
        executeWithContext = { args, ctx -> runRead(args, ctx) },
    )
}

private fun createShellKillTool(
    workspace: WorkspaceEntity,
    needsApproval: (String) -> Boolean,
    filesScope: String?,
    backgroundContext: WorkspaceBackgroundContext,
    description: String = BuiltinToolCatalog.require(BuiltinToolIds.WORKSPACE_SHELL_KILL).defaultDescription,
): Tool {
    suspend fun runKill(args: JsonElement, toolContext: ToolExecutionContext?): List<UIMessagePart> {
        val params = args.jsonObject
        val taskId = params.string("task_id")?.trim()?.takeIf { it.isNotEmpty() }
            ?: error("task_id is required")
        val owner = buildBackgroundOwner(backgroundContext, workspace, filesScope, toolContext)
        return try {
            val result = backgroundContext.manager.kill(owner = owner, taskId = taskId)
            val task = result.task
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("taskId", task.taskId)
                        put("status", task.status.wireName)
                        put("confirmed", result.confirmed)
                        put("alreadyFinished", result.alreadyFinished)
                        task.exitCode?.let { put("exitCode", it) }
                        put("logPath", task.logPath)
                        task.stillAlivePid?.let { put("stillAlivePid", it) }
                        if (!result.confirmed) {
                            put(
                                "warning",
                                "Process exit could not be confirmed yet; task remains in '${task.status.wireName}' state and must be checked manually.",
                            )
                        }
                    }.toString(),
                ),
            )
        } catch (e: BackgroundTaskNotFoundException) {
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("status", "not_found")
                        put("error", e.message ?: "Background task not found: $taskId")
                    }.toString(),
                ),
            )
        } catch (e: BackgroundTaskAccessDeniedException) {
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("status", "access_denied")
                        put("error", e.message ?: "Access denied for background task: $taskId")
                    }.toString(),
                ),
            )
        }
    }

    return Tool(
        name = BuiltinToolIds.WORKSPACE_SHELL_KILL,
        description = description,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("task_id", buildJsonObject {
                        put("type", "string")
                        put("description", "Task id returned by workspace_shell with run_in_background=true.")
                    })
                },
                required = listOf("task_id"),
            )
        },
        needsApproval = { needsApproval(BuiltinToolIds.WORKSPACE_SHELL_KILL) },
        workspaceIdentity = workspaceToolIdentity(workspace, BuiltinToolIds.WORKSPACE_SHELL_KILL),
        execute = { runKill(it, null) },
        executeWithContext = { args, ctx -> runKill(args, ctx) },
    )
}

internal fun formatShellResult(
    result: WorkspaceCommandResult,
): UIMessagePart.Text {
    val capture = if (result.truncated) {
        UpstreamCaptureTruncation(MAX_OUTPUT_CHARS, result.stdoutTruncated, result.stderrTruncated)
    } else null
    return UIMessagePart.Text(
        buildJsonObject {
            put("exitCode", result.exitCode)
            put("timedOut", result.timedOut)
            if (capture != null) {
                put("truncated", true)
                put("captureLimitCharsPerStream", capture.limitCharsPerStream)
                put("stdoutTruncated", capture.stdoutTruncated)
                put("stderrTruncated", capture.stderrTruncated)
            }
            put("stdout", result.stdout)
            put("stderr", result.stderr)
        }.toString(),
        metadata = capture?.toMetadata(),
    )
}

private fun kotlinx.serialization.json.JsonObject.string(name: String): String? =
    this[name]?.jsonPrimitive?.contentOrNull

/** 超大文件错误文案：按 shell 族/编辑器的真实启用面给回读方案，不推荐已禁用或无法访问该路径的工具。 */
internal fun oversizedFileReadMessage(
    workspace: WorkspaceEntity,
    path: String,
    sizeBytes: Long,
    remotePath: String? = null,
): String {
    val sizeMb = "${sizeBytes / 1024 / 1024}MB"
    val maxMb = "${MAX_READ_FILE_BYTES / 1024 / 1024}MB"
    val prefix = "File is too large to read: $path ($sizeMb, max $maxMb)."
    val parsed = WorkspaceToolEnablement.tryParse(workspace.toolEnablement)
    val normalizedPath = path.replace('\\', '/').trim()
    val phoneLocalOnRemote = workspace.remoteEnabled && (
        normalizedPath == me.rerere.rikkihub.data.workspace.WorkspaceRequestCapabilities.TOOL_OUTPUTS_GUEST_PATH ||
            normalizedPath.startsWith("${me.rerere.rikkihub.data.workspace.WorkspaceRequestCapabilities.TOOL_OUTPUTS_GUEST_PATH}/") ||
            normalizedPath == "/subagent_runs" ||
            normalizedPath.startsWith("/subagent_runs/")
        )
    val shellTool = when {
        phoneLocalOnRemote -> null // 远程 shell 运行在电脑端，无法访问手机本地 /tool_outputs 与 /subagent_runs
        parsed == null -> null // 配置损坏 fail-closed：不推荐任何工具
        workspace.mode == WorkspaceMode.FREEHAND ->
            BuiltinToolIds.BASH.takeIf { workspace.isFreehandCommandEnabled() && workspace.hasToolBackend(it) }
        else -> BuiltinToolIds.WORKSPACE_SHELL.takeIf { parsed.toolEnabled(it) && workspace.hasToolBackend(it) }
    }
    val remoteNonPosix = workspace.isSsh &&
        me.rerere.rikkihub.data.workspace.inferRemotePathStyle(remotePath) != me.rerere.rikkihub.data.workspace.RemotePathStyle.POSIX
    val onlyMode = workspace.effectiveCodemodeMode == CodemodeMode.ONLY
    return when {
        shellTool != null -> if (onlyMode) {
            "$prefix Use `codemode` with `tools.$shellTool` to inspect parts of the file."
        } else if (remoteNonPosix) {
            "$prefix Use `$shellTool` with remote shell commands to inspect parts of the file."
        } else {
            "$prefix Use `$shellTool` commands like head, tail, or grep to read parts of it."
        }
        phoneLocalOnRemote ->
            "$prefix This phone-local file exceeds the local reader size limit and cannot be accessed by remote shell commands."
        else ->
            "$prefix No shell or file-view tool is enabled for this workspace; " +
                "ask the user to split the file or enable a readback tool."
    }
}

internal suspend fun WorkRun.checkReviewSource(workspaceId: String, path: String, digest: String) {
    val canonical = path.split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")
    check(ledger.pinReviewRead(task, target.parentAttempt, "$workspaceId/$canonical", digest)) {
        "The review source changed. This version was not delivered."
    }
}

private suspend fun WorkspaceRepository.readImageInRootfs(
    workspaceId: String,
    path: String,
    filesScope: String?,
): List<UIMessagePart> {
    val vault = currentCoroutineContext()[CodemodeImageVaultElement]?.vault
    val review = currentCoroutineContext()[WorkRun]?.takeIf { it.task.independent }
    suspend fun copyImage(out: OutputStream) {
        val digest = review?.let { MessageDigest.getInstance("SHA-256") }
        exportRootfsFile(workspaceId, path, digest?.let { DigestOutputStream(out, it) } ?: out, filesScope)
        if (review != null) review.checkReviewSource(workspaceId, path, checkNotNull(digest).digest().toHexString())
    }
    if (vault != null) {
        val mime = when (path.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> "image/png"
        }
        val handle = vault.stageImage(mime) { copyImage(it) }
        val result = buildJsonObject {
            put("path", path)
            put("imageRef", handle)
            put("mimeType", mime)
            put("description", "Image staged for Codemode. Pass image(result.imageRef) to return it to the conversation.")
        }.toString()
        return listOf(UIMessagePart.Text(result))
    }
    val result = buildJsonObject {
        put("path", path)
        put("description", "Image file read successfully")
    }.toString()
    if (result.length > WORKSPACE_READ_FILE_HARD_JSON_LIMIT) readFileBudgetExceeded(path)

    val filesManager = getKoin().get<FilesManager>()
    val stored = filesManager.saveManagedUpload("image.png", "image/png", ::copyImage)
    val imageSend = getKoin().get<SettingsStore>().settingsFlow.value.displaySetting.imageSend
    return listOf(
        UIMessagePart.Image(url = checkNotNull(filesManager.resolveUploadFile(stored)).toUri().toString())
            .withImageSend(imageSend),
        UIMessagePart.Text(result),
    )
}

private suspend fun WorkspaceRepository.writeToolText(
    workspace: WorkspaceEntity,
    path: String,
    text: String,
    overwrite: Boolean,
    filesScope: String?,
): WorkspaceFileEntry {
    val latest = getById(workspace.id) ?: workspace
    val execution = currentCoroutineContext()[ToolReview.Execution]
    val reviewed = execution?.target
    if (execution != null && reviewed != null) {
        check(execution.authorized() && reviewed.display["path"] == JsonPrimitive(path) &&
            (reviewed.after == null || reviewed.after == text)
        ) { "审批目标已变更，本次未写入。" }
        val relative = reviewed.relative
        val revision = reviewed.revision
        if (relative != null && revision != null && overwrite && reviewed.before != null &&
            !reviewed.before.startsWith('\uFEFF') && '\r' !in reviewed.before && '\r' !in text
        ) {
            require(!WorkspaceManager.isReservedFileToolPath(path))
            check(filesRelativePath(latest.id, path, filesScope) == relative)
            val written = writeApprovedText(latest, relative, text, revision, execution.authorized)
                .copy(path = path)
            execution.written = true
            currentCoroutineContext()[WorkRun]?.files?.written(latest.id, path, text, filesScope, written)
            return written
        }
    }
    val replace = overwrite && reviewed?.display?.get("operation") != JsonPrimitive("create")
    val entry = when {
        latest.remoteEnabled -> writeRootfsText(latest.id, path, text, replace, filesScope)
        else -> {
            require(!WorkspaceManager.isReservedFileToolPath(path)) {
                "Path is reserved and cannot be accessed by file tools: $path"
            }
            if (!latest.shellReady) {
                writeRootfsText(latest.id, path, text, replace, filesScope, createMissingParents = true)
            } else writeTextInRootfs(latest.id, path, text, replace, filesScope).also { entry ->
                currentCoroutineContext()[WorkRun]?.files?.written(latest.id, path, text, filesScope, entry)
            }
        }
    }
    execution?.written = true
    return entry
}

// Different tools and workspaces can mount the same FUSE directory under different aliases.
// Bound the lock count and keep the original exclusive open for writers outside this process.
private val deviceCreateLocks = Array(64) { Mutex() }

private fun String.deviceFilePath(): String? {
    val segments = split('/').filter { it.isNotEmpty() && it != "." }
    if (segments.size < 3 || segments.first() != WorkspaceDeviceDirectoryGuard.DEVICE_GUEST_ROOT.trimStart('/') ||
        !segments[1].matches(WorkspaceDeviceDirectoryGuard.ALIAS_REGEX)
    ) return null
    return segments.drop(2).joinToString("/")
}

private suspend fun WorkspaceRepository.writeTextInRootfs(
    workspaceId: String,
    path: String,
    text: String,
    overwrite: Boolean,
    filesScope: String?,
): WorkspaceFileEntry {
    // The write runs in a shell; a confined shell would silently create outside paths in the
    // scratch shell tree, so the file-tool boundary rejects them first.
    if (filesScope != null) statRootfs(workspaceId, path, filesScope)
    suspend fun write(): WorkspaceFileEntry {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val result = runRootfsCommand(
            workspaceId = workspaceId,
            filesScope = filesScope,
            action = "Write file",
            command = buildWriteTextInRootfsCommand(path, bytes.size, overwrite),
            stdin = bytes,
        )
        return result.stdout.parseRootfsEntry()
    }
    val devicePath = if (overwrite) null else path.deviceFilePath()
    if (devicePath == null) return write()
    val index = (devicePath.lowercase().hashCode() and Int.MAX_VALUE) % deviceCreateLocks.size
    return deviceCreateLocks[index].withLock { write() }
}

internal fun buildWriteTextInRootfsCommand(
    path: String,
    expectedBytes: Int,
    overwrite: Boolean,
    tempFileName: String = workspaceTempFileName(),
): String {
    val pathArg = path.shellQuote()
    val existsMessage = "File already exists: $path".shellQuote()
    if (!overwrite) {
        val deviceFile = path.deviceFilePath() != null
        val parentStat = $$"""stat -L -c '%d:%i' -- "$parent" 2>/dev/null"""
        val rememberParent = if (deviceFile) "__rikki_parent_id=\$($parentStat) || __rikki_parent_id=" else ""
        // Android shared storage may not show a competing creation immediately. Only recheck
        // a missing target under the same parent, without retrying the exclusive open.
        val classifyConflict = if (deviceFile) $$"""
            target=$$pathArg
            case "$__rikki_err" in
              *"$target: cannot overwrite existing file"|*"$target: File exists")
                __rikki_err=$$existsMessage
                ;;
              *"$target: No such file or directory")
                for delay in 0 0.01 0.02 0.04; do
                  [ -n "$__rikki_parent_id" ] || break
                  [ "$delay" = 0 ] || sleep "$delay" >/dev/null 2>&1 || break
                  [ -d "$parent" ] && [ -x "$parent" ] || break
                  __rikki_current_id=$($$parentStat) || break
                  [ "$__rikki_current_id" = "$__rikki_parent_id" ] || break
                  if [ -e "$target" ] || [ -L "$target" ]; then
                    __rikki_err=$$existsMessage
                    break
                  fi
                done
                ;;
            esac
        """ else """
            if [ -e $pathArg ] || [ -L $pathArg ]; then
              __rikki_err=$existsMessage
            fi
        """
        // The winning writer can also see ENOENT just after close. Read one non-following
        // stat snapshot for both the length check and the result, never reopening for write.
        val readBack = if (deviceFile) $$"""
            target=$$pathArg
            __rikki_written=
            for delay in 0 0.01 0.02 0.04; do
              if [ "$delay" != 0 ]; then
                [ -n "$__rikki_parent_id" ] || break
                sleep "$delay" >/dev/null 2>&1 || break
                __rikki_current_id=$($$parentStat) || break
                [ "$__rikki_current_id" = "$__rikki_parent_id" ] || break
              fi
              if __rikki_meta=$(stat -c '%f:%s:%Y' -- "$target" 2>&1); then
                case "$__rikki_meta" in
                  8???:*) ;;
                  *) printf 'Not a regular file: %s\n' "$target" >&2; exit 1 ;;
                esac
                __rikki_meta=${__rikki_meta#*:}
                __rikki_written=${__rikki_meta%:*}
                __rikki_mtime=${__rikki_meta##*:}
                break
              fi
              case "$__rikki_meta" in
                *": No such file or directory") ;;
                *) break ;;
              esac
            done
            if [ -z "$__rikki_written" ]; then
              printf '%s\n' "$__rikki_meta" >&2
              exit 1
            fi
        """ else $$"""__rikki_written=$(stat -c '%s' -- $$pathArg) || exit 1"""
        val entry = if (deviceFile) {
            $$"""printf 'f\0%s\0%s\0%s\0' "$__rikki_written" "$__rikki_mtime" "$target" """
        } else statEntryCommand(path)
        return """
            if [ -e $pathArg ] || [ -L $pathArg ]; then
              printf '%s\n' $existsMessage >&2
              exit 1
            fi
            parent=${'$'}(dirname -- $pathArg) || exit 1
            mkdir -p -- "${'$'}parent" || exit 1
            $rememberParent
            # POSIX set -C opens with O_CREAT|O_EXCL so concurrent creators cannot clobber each other.
            # Run inside a subshell because dash/busybox sh abort the whole shell on special-builtin
            # redirection errors, and emit a sentinel on fd 3 once the path is claimed so write errors
            # (ENOSPC/EFBIG) are never misreported as "File already exists".
            __rikki_err=${'$'}( ( set -C; { printf '__RIKKI_CLAIMED__:' >&3; cat 3>&-; } > $pathArg ) 3>&1 2>&1 )
            __rikki_rc=${'$'}?
            if [ "${'$'}__rikki_rc" -ne 0 ]; then
              case "${'$'}__rikki_err" in
                __RIKKI_CLAIMED__:*)
                  __rikki_msg=${'$'}{__rikki_err#__RIKKI_CLAIMED__:}
                  [ -n "${'$'}__rikki_msg" ] && printf '%s\n' "${'$'}__rikki_msg" >&2
                  exit "${'$'}__rikki_rc"
                  ;;
                *)
                  $classifyConflict
                  [ -n "${'$'}__rikki_err" ] && printf '%s\n' "${'$'}__rikki_err" >&2
                  exit 1
                  ;;
              esac
            fi
            $readBack
            if [ "${'$'}__rikki_written" != "$expectedBytes" ]; then
              printf 'Incomplete write (%s/%s bytes): %s\n' "${'$'}__rikki_written" "$expectedBytes" $pathArg >&2
              exit 1
            fi
            $entry
        """.trimIndent()
    }
    return """
        if [ -e $pathArg ] && [ ! -f $pathArg ]; then
          printf '%s\n' ${"Path is not a file: $path".shellQuote()} >&2
          exit 1
        fi
        parent=${'$'}(dirname -- $pathArg) || exit 1
        mkdir -p -- "${'$'}parent" || exit 1
        # Write a sibling temp file, then rename it over the target, so an interrupted write (timeout,
        # stop, full disk) leaves the old file whole. A symlink keeps pointing at the file it names.
        target=$pathArg
        if [ -L "${'$'}target" ]; then target=${'$'}(readlink -f -- "${'$'}target") || exit 1; fi
        target_dir=${'$'}(dirname -- "${'$'}target") || exit 1
        tmp="${'$'}{target_dir%/}/$tempFileName"
        trap 'rm -f -- "${'$'}tmp"' EXIT
        cat > "${'$'}tmp" || exit 1
        __rikki_written=${'$'}(stat -c '%s' -- "${'$'}tmp") || exit 1
        if [ "${'$'}__rikki_written" != "$expectedBytes" ]; then
          printf 'Incomplete write (%s/%s bytes): %s\n' "${'$'}__rikki_written" "$expectedBytes" $pathArg >&2
          exit 1
        fi
        if [ -e "${'$'}target" ]; then
          mode=${'$'}(stat -c '%a' -- "${'$'}target") || exit 1
          [ "${'$'}(stat -c '%a' -- "${'$'}tmp")" = "${'$'}mode" ] || chmod "${'$'}mode" "${'$'}tmp" || exit 1
        fi
        mv -f -- "${'$'}tmp" "${'$'}target" || exit 1
        for __rikki_tmp in "${'$'}{target_dir%/}"/$WORKSPACE_TEMP_FILE_GLOB; do
          if [ -e "${'$'}__rikki_tmp" ] || [ -L "${'$'}__rikki_tmp" ]; then
            find -H "${'$'}target_dir" -maxdepth 1 -name '$WORKSPACE_TEMP_FILE_GLOB' -type f -mmin +$WORKSPACE_TEMP_FILE_MAX_AGE_MINUTES -exec rm -f -- {} +
          fi
          break
        done >/dev/null 2>&1 || true
        ${statEntryCommand(path)}
    """.trimIndent()
}

private suspend fun WorkspaceRepository.runRootfsCommand(
    workspaceId: String,
    action: String,
    command: String,
    stdin: ByteArray? = null,
    filesScope: String? = null,
): WorkspaceCommandResult {
    val result = executeCommand(
        id = workspaceId,
        command = command,
        timeoutMillis = WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS,
        stdin = stdin,
        filesScope = filesScope,
    )
    if (result.timedOut) {
        error("$action timed out")
    }
    if (result.exitCode != 0) {
        val message = result.stderr.ifBlank { result.stdout }.trim()
        error(if (message.isBlank()) "$action failed with exit code ${result.exitCode}" else message)
    }
    if (result.truncated) {
        error("$action output is too large")
    }
    return result
}

private fun statEntryCommand(path: String): String {
    val pathArg = path.shellQuote()
    return """
        if [ -d $pathArg ]; then entry_type=d; else entry_type=f; fi
        entry_size=${'$'}(stat -c '%s' -- $pathArg) || exit 1
        entry_mtime=${'$'}(stat -c '%Y' -- $pathArg) || exit 1
        printf '%s\0%s\0%s\0%s\0' "${'$'}entry_type" "${'$'}entry_size" "${'$'}entry_mtime" $pathArg
    """.trimIndent()
}

private fun String.parseRootfsEntry(): WorkspaceFileEntry =
    parseRootfsEntries().singleOrNull() ?: error("Invalid file metadata output")

private fun String.parseRootfsEntries(): List<WorkspaceFileEntry> {
    val fields = split('\u0000').dropLastWhile { it.isEmpty() }
    require(fields.size % 4 == 0) { "Invalid file metadata output" }
    return fields.chunked(4).map { chunk ->
        val type = chunk[0]
        val size = chunk[1].toLongOrNull() ?: error("Invalid file size: ${chunk[1]}")
        val updatedAt = (chunk[2].toLongOrNull() ?: error("Invalid file mtime: ${chunk[2]}")) * 1_000L
        val path = chunk[3]
        WorkspaceFileEntry(
            path = path,
            name = path.rootfsName(),
            isDirectory = type == "d",
            sizeBytes = size,
            updatedAt = updatedAt,
        )
    }
}

internal fun kotlinx.serialization.json.JsonObject.absolutePath(
    name: String,
    remoteEnabled: Boolean = false,
    exactName: Boolean = false,
): String {
    val raw = string(name)?.replace('\\', '/') ?: error("$name is required")
    val path = if (exactName) raw.trimStart() else raw.trim()
    require(path.isNotBlank()) { "$name is required" }
    require(!path.contains('\u0000')) { "$name contains invalid character" }
    require(!path.split('/').any { it == ".." }) { "$name must not contain '..' segments" }
    if (remoteEnabled) {
        if (me.rerere.workspace.ssh.SshRemotePaths.isWindowsDriveRelativePath(path)) {
            throw IllegalArgumentException("$name cannot be a drive-relative Windows path: $path")
        }
        if (me.rerere.workspace.ssh.SshRemotePaths.isStrictWindowsAbsolutePath(path)) {
            return path
        }
        require(path.startsWith("/")) {
            "$name must be a virtual `/workspace/...` path or a full absolute path inside the connected remote directory"
        }
        return path
    }
    require(path.startsWith("/")) { "$name must be an absolute path inside Rootfs" }
    return path
}

private fun String.rootfsName(): String =
    trimEnd('/').substringAfterLast('/').ifBlank { "/" }

private fun String.shellQuote(): String =
    "'" + replace("'", "'\"'\"'") + "'"

internal fun JsonObjectBuilder.putPathProperty(
    required: Boolean,
    remoteEnabled: Boolean = false,
    allowRealAbsolutePath: Boolean = false,
    isSandbox: Boolean = false,
) {
    put("path", buildJsonObject {
        put("type", "string")
        val desc = if (isSandbox) {
            val prefix = if (required) "" else "Optional "
            "${prefix}virtual path under /workspace (e.g. /workspace/notes.md) or an absolute POSIX path inside the cloud sandbox."
        } else if (remoteEnabled) {
            val prefix = if (required) "" else "Optional "
            val realNote = if (allowRealAbsolutePath) {
                " or a real absolute path inside the connected remote directory"
            } else {
                ""
            }
            "${prefix}virtual path under /workspace (e.g. /workspace/notes.md)$realNote."
        } else if (required) {
            "Absolute path inside Rootfs. Use /workspace for the workspace files area."
        } else {
            "Optional absolute path inside Rootfs. Use /workspace for the workspace files area."
        }
        put("description", desc)
    })
}

private fun WorkspaceFileEntry.toJson() = buildJsonObject {
    put("path", path)
    put("name", name)
    put("isDirectory", isDirectory)
    put("sizeBytes", sizeBytes)
    put("updatedAt", updatedAt)
}
