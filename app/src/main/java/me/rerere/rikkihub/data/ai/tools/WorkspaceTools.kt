package me.rerere.rikkihub.data.ai.tools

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
import me.rerere.rikkihub.data.book.BookStore
import me.rerere.rikkihub.data.book.history.BookHistory
import me.rerere.rikkihub.data.book.history.BookLockedException
import me.rerere.rikkihub.data.book.history.HistorySource
import me.rerere.rikkihub.data.book.history.LockReport
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.freehand.FreehandBashExecutor
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.repository.WorkspaceTextWindow
import me.rerere.rikkihub.data.workspace.UpstreamCaptureTruncation
import me.rerere.rikkihub.utils.generateUnifiedDiff
import me.rerere.rikkihub.data.model.GenericSubagentDefaults
import me.rerere.rikkihub.service.WorkRun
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
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import org.koin.java.KoinJavaComponent.getKoin

internal const val FREEHAND_BASH_IMPLEMENTATION_ID = "freehand_bash"

private const val SHELL_TIMEOUT_MAX_SECONDS = 600L
private const val MAX_READ_FILE_BYTES = 8L * 1024 * 1024
internal const val WORKSPACE_READ_FILE_DEFAULT_MAX_CHARS = 24_000
internal const val WORKSPACE_READ_FILE_HARD_JSON_LIMIT = 30_000
internal const val CODEMODE_WORKSPACE_READ_FILE_HARD_JSON_LIMIT = 256 * 1024

val WorkspaceToolDefaultApprovals: Map<String, Boolean> = mapOf(
    "workspace_read_file" to false,
    "workspace_write_file" to false,
    "workspace_edit_file" to false,
    "workspace_shell" to false,
    BuiltinToolIds.BASH to false,
    BuiltinToolIds.STR_REPLACE_EDITOR to false,
    BuiltinToolIds.SUBAGENT to false,
    BuiltinToolIds.BOOK_CONTENTS to false,
    BuiltinToolIds.BOOK_READ to false,
    BuiltinToolIds.BOOK_SEARCH to false,
    BuiltinToolIds.BOOK_UPDATE to false,
)

fun resolveWorkspaceToolApproval(
    name: String,
    overrides: Map<String, Boolean>,
    remoteEnabled: Boolean = false,
): Boolean = overrides[name] ?: when {
    remoteEnabled && (
        name == BuiltinToolIds.WORKSPACE_SHELL ||
            name == BuiltinToolIds.BASH ||
            name == BuiltinToolIds.SUBAGENT
        ) -> true
    else -> WorkspaceToolDefaultApprovals[name] ?: false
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
    persistentBashSessionManager: WorkspacePersistentBashSessionManager? = null,
    subagentHost: WorkspaceSubagentHost? = null,
    includeSubagent: Boolean = true,
    preloadedWorkspace: WorkspaceEntity? = null,
    toolRunner: WorkspaceToolRunner? = null,
    caller: WorkspaceToolCaller = WorkspaceToolCaller.PARENT,
    filesScope: String? = null,
): List<Tool> {
    if (workspaceId.isNullOrBlank()) return emptyList()
    val workspace = preloadedWorkspace ?: workspaceRepository.getById(workspaceId) ?: return emptyList()
    val remotePath = if (workspace.remoteEnabled) workspaceRepository.remotePath(workspace.id) else null
    return buildWorkspaceTools(
        workspace = workspace,
        workspaceRepository = workspaceRepository,
        cwd = cwd,
        persistentBashSessionManager = persistentBashSessionManager,
        subagentHost = subagentHost,
        includeSubagent = includeSubagent,
        toolRunner = toolRunner,
        caller = caller,
        loadWorkspace = { id -> workspaceRepository.getById(id) },
        filesScope = filesScope,
        remotePath = remotePath,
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
    persistentBashSessionManager: WorkspacePersistentBashSessionManager? = null,
    subagentHost: WorkspaceSubagentHost? = null,
    includeSubagent: Boolean = true,
    toolRunner: WorkspaceToolRunner? = null,
    caller: WorkspaceToolCaller = WorkspaceToolCaller.PARENT,
    loadWorkspace: suspend (String) -> WorkspaceEntity?,
    subagentCatalog: SubagentCatalogSnapshot? = null,
    /** Working-directory confinement ([me.rerere.workspace.WorkspaceFilesScope]); null = whole workspace. */
    filesScope: String? = null,
    /** Book tools of a book workspace; null = none. */
    bookStore: BookStore? = null,
    /** Raw configured remote directory path (when workspace.remoteEnabled == true). */
    remotePath: String? = null,
    allowedStableIds: Set<String>? = null,
): List<Tool> {
    // schema 过滤口径与守卫一致：目录损坏（!filesReady）一个工具都不声明；未装 Linux 时文件/子代理/作品/codemode 工具正常声明，命令行工具由 hasToolBackend 过滤
    if (!workspace.filesReady || workspace.hasConflictingModeFlags) return emptyList()
    val approvalOverrides = workspace.toolApprovalOverrides()
    fun needsApproval(name: String) = resolveWorkspaceToolApproval(name, approvalOverrides, workspace.remoteEnabled)
    val remoteContext = if (workspace.remoteEnabled) {
        me.rerere.rikkihub.data.workspace.buildRemotePromptContext(remotePath, filesScope)
    } else {
        null
    }
    val directPlaceholders = builtinToolPlaceholders(cwd = cwd, workspaceName = workspace.name)
    val promptLanguage = workspace.promptLanguage()
    fun defaultDesc(stableId: String): String {
        val raw = remoteContext?.let {
            me.rerere.rikkihub.data.workspace.remoteWorkspaceToolDescription(
                stableId = stableId,
                promptLanguage = promptLanguage,
                context = it,
                isBookMode = workspace.bookMode,
            )
        } ?: BuiltinToolCatalog.require(stableId).defaultDescription
        return interpolateToolText(raw, directPlaceholders)
    }

    val enabledIds = declaredWorkspaceToolIds(workspace).let { ids ->
        if (allowedStableIds == null) ids else ids.intersect(allowedStableIds)
    }
    // 候选身份统一取装配时刻的 per-tool epoch（runner.currentToolEpoch）；
    // activationEpoch 与守卫 admission.expectedToolEpoch 同源，防关→开旧实例复活。
    fun identityOf(stableId: String) = workspaceToolIdentity(workspace, stableId, toolRunner)
    // 守卫身份与 Tool.workspaceIdentity 同源——候选 createXxx 的裸身份
    // （无 runner，epoch/session=0/null）一律覆写为带 runner 读数的签发身份，
    // 否则 admission.expectedToolEpoch 与 binding 检查形同虚设。
    fun guard(identity: WorkspaceToolIdentity) = { tool: Tool ->
        tool.copy(workspaceIdentity = identity)
            .withWorkspaceExecutionGuard(identity, loadWorkspace, toolRunner, caller)
    }

    if (workspace.mode == WorkspaceMode.FREEHAND) {
        if (caller != WorkspaceToolCaller.PARENT || BuiltinToolIds.BASH !in enabledIds) return emptyList()
        val identity = identityOf(BuiltinToolIds.BASH)
        val bash = Tool(
            name = BuiltinToolIds.BASH,
            description = "执行 Bash 命令，返回标准输出、错误输出、退出状态和耗时。长输出只显示首尾。完整结果可回读时会附上文件路径。",
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("command", buildJsonObject {
                            put("type", "string")
                            put("description", "要执行的命令或脚本正文。")
                        })
                        put("timeout_s", buildJsonObject {
                            put("type", "integer")
                            put("minimum", 1)
                            put("maximum", 86_400)
                            put("description", "本次命令的最长运行秒数，省略时为 120 秒。")
                        })
                    },
                    required = listOf("command"),
                    additionalProperties = false,
                )
            },
            needsApproval = { resolveFreehandBashApproval(approvalOverrides, workspace.remoteEnabled) },
            executeWithContext = { args, execution ->
                val executor = checkNotNull(currentCoroutineContext()[FreehandBashExecutor]) { "Freehand 仅支持主聊天执行命令。" }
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
        // 作品结构只有一份，限定到子目录的会话看不到全书，不给作品工具
        if (filesScope == null && bookStore != null) {
            createBookTools(workspace, ::needsApproval, bookStore, runCatching { getKoin().get<BookHistory>() }.getOrNull())
                .filter { it.name in enabledIds }
                .forEach { add(it.let(guard(identityOf(it.name)))) }
        }
        if (workspace.harnessMinimal) {
            if (BuiltinToolIds.BASH in enabledIds) {
                val bashManager = persistentBashSessionManager
                    ?: error("DeepSeek Harness workspace requires a persistent bash session manager")
                add(
                    createPersistentBashTool(
                        workspace = workspace,
                        needsApproval = ::needsApproval,
                        sessionManager = bashManager,
                        filesScope = filesScope,
                        description = defaultDesc(BuiltinToolIds.BASH),
                    ).let(guard(identityOf(BuiltinToolIds.BASH))),
                )
            }
            if (BuiltinToolIds.STR_REPLACE_EDITOR in enabledIds) {
                add(
                    createStrReplaceEditorTool(
                        workspace = workspace,
                        needsApproval = ::needsApproval,
                        workspaceRepository = workspaceRepository,
                        filesScope = filesScope,
                        description = defaultDesc(BuiltinToolIds.STR_REPLACE_EDITOR),
                        allowRealAbsolutePath = allowRealAbsolutePath,
                    ).let(guard(identityOf(BuiltinToolIds.STR_REPLACE_EDITOR))),
                )
            }
        } else {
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
                val shellCwd = if (workspace.remoteEnabled) {
                    cwd
                } else {
                    cwd?.let(me.rerere.workspace.ssh.SshRemotePaths::stripVirtualWorkspacePrefix)
                }
                add(
                    createShellTool(
                        workspace = workspace,
                        needsApproval = ::needsApproval,
                        workspaceRepository = workspaceRepository,
                        defaultCwd = shellCwd,
                        filesScope = filesScope,
                        description = defaultDesc(BuiltinToolIds.WORKSPACE_SHELL),
                    ).let(guard(identityOf(BuiltinToolIds.WORKSPACE_SHELL))),
                )
            }
        }
        // subagent 工具按启用面装配；includeSubagent=false 用于子代理 child，保持不可递归
        if (includeSubagent && subagentHost != null && BuiltinToolIds.SUBAGENT in enabledIds) {
            val catalog = subagentCatalog ?: captureSubagentCatalog(
                workspace, subagentHost, includeBookTools = filesScope == null && bookStore != null,
            )
            if (!catalog.allowGeneric && catalog.available.isEmpty()) return@buildList
            add(
                createSubagentTool(
                    workspace = workspace,
                    needsApproval = ::needsApproval,
                    host = subagentHost,
                    workspaceRepository = workspaceRepository,
                    cwd = cwd,
                    persistentBashSessionManager = persistentBashSessionManager,
                    toolRunner = toolRunner,
                    catalog = catalog,
                    filesScope = filesScope,
                    bookStore = bookStore,
                    description = defaultDesc(BuiltinToolIds.SUBAGENT),
                ).let(guard(identityOf(BuiltinToolIds.SUBAGENT))),
            )
        }
    }
}

private fun requireWorkspaceRepo(repo: WorkspaceRepository?): WorkspaceRepository =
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
) = Tool(
    name = BuiltinToolIds.WORKSPACE_READ_FILE,
    description = description,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(required = true, remoteEnabled = workspace.remoteEnabled, allowRealAbsolutePath = allowRealAbsolutePath)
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
        val path = params.absolutePath("path", remoteEnabled = workspace.remoteEnabled)
        if (!workspace.remoteEnabled) {
            require(!me.rerere.workspace.WorkspaceManager.isReservedFileToolPath(path)) {
                "Path is reserved and cannot be accessed by file tools: $path"
            }
        }
        val offset = params.readFileInteger("offset", minimum = 0)
        val requestedMaxChars = params.readFileInteger("max_chars", minimum = 1)
        val paginated = offset != null || requestedMaxChars != null
        try {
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
                val review = currentCoroutineContext()[WorkRun]?.takeIf { it.task.independent }
                val window = if (review == null) {
                    repo.readRootfsTextWindow(
                        workspace.id, path, MAX_READ_FILE_BYTES, start, if (paginated) maxChars else hardLimit, filesScope,
                    )
                } else {
                    // Pin the whole byte stream, not a requested page or a mutable filename.
                    val bytes = repo.readRootfsBytesBounded(workspace.id, path, MAX_READ_FILE_BYTES, filesScope)
                    review.checkReviewSource(workspace.id, path, MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
                    val text = bytes.toString(Charsets.UTF_8)
                    WorkspaceTextWindow(0, text, text.length)
                }
                listOf(UIMessagePart.Text(formatReadFileJson(path, window, start, maxChars, allowWholeFile = !paginated, budget = hardLimit)))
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
                putPathProperty(required = true, remoteEnabled = workspace.remoteEnabled, allowRealAbsolutePath = allowRealAbsolutePath)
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
        val path = params.absolutePath("path", remoteEnabled = workspace.remoteEnabled)
        val text = params.string("text") ?: error("text is required")
        val overwrite = params["overwrite"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true
        try {
            val entry = repo.writeToolText(workspace, path, text, overwrite, filesScope)
            listOf(UIMessagePart.Text(entry.toJson().toString()))
        } catch (locked: BookLockedException) {
            lockRefusal(workspace, locked, path)
        }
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
                putPathProperty(required = true, remoteEnabled = workspace.remoteEnabled, allowRealAbsolutePath = allowRealAbsolutePath)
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
        val path = params.absolutePath("path", remoteEnabled = workspace.remoteEnabled)
        if (!workspace.remoteEnabled) {
            require(!me.rerere.workspace.WorkspaceManager.isReservedFileToolPath(path)) {
                "Path is reserved and cannot be accessed by file tools: $path"
            }
        }
        val oldText = params.string("old_text") ?: error("old_text is required")
        val newText = params.string("new_text") ?: error("new_text is required")
        val replaceAll = params["replace_all"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
        require(oldText.isNotEmpty()) { "old_text must not be empty" }

        val original = try {
            repo.readRootfsBytesBounded(workspace.id, path, MAX_READ_FILE_BYTES, filesScope)
                .toString(Charsets.UTF_8)
        } catch (e: WorkspaceFileReadLimitExceededException) {
            val latest = repo.getById(workspace.id) ?: workspace
            error(oversizedFileReadMessage(latest, path, e.bytesRead, remotePath))
        }
        // 逐级尝试 exact -> line_trimmed -> block_anchor 替换器, 见 TextReplacers.kt
        val result = try {
            replaceText(original, oldText, newText, replaceAll)
        } catch (e: IllegalArgumentException) {
            error("${e.message} (path: $path)")
        }
        try {
            val entry = repo.writeToolText(workspace, path, result.updated, overwrite = true, filesScope = filesScope)
            val diff = generateUnifiedDiff(original, result.updated, entry.path)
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
        } catch (locked: BookLockedException) {
            lockRefusal(workspace, locked, path)
        }
    },
)

private fun createPersistentBashTool(
    workspace: WorkspaceEntity,
    needsApproval: (String) -> Boolean,
    sessionManager: WorkspacePersistentBashSessionManager,
    filesScope: String?,
    description: String = BuiltinToolCatalog.require(BuiltinToolIds.BASH).defaultDescription,
) = Tool(
    name = BuiltinToolIds.BASH,
    description = description,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("command", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        if (workspace.remoteEnabled) {
                            "The shell command to run on the remote computer. Relative paths are preferred."
                        } else {
                            "The bash command to run. Relative path is preferred in the command."
                        },
                    )
                })
            },
            required = listOf("command"),
        )
    },
    needsApproval = { needsApproval(BuiltinToolIds.BASH) },
    workspaceIdentity = workspaceToolIdentity(workspace, BuiltinToolIds.BASH),
    execute = {
        val command = it.jsonObject.string("command") ?: error("command is required")
        require(command.isNotBlank()) { "command must be a non-empty string" }
        val output = sessionManager.execute(workspace.id, command, filesScope = filesScope)
        listOf(UIMessagePart.Text(output))
    },
)

private fun createStrReplaceEditorTool(
    workspace: WorkspaceEntity,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository?,
    filesScope: String?,
    description: String = BuiltinToolCatalog.require(BuiltinToolIds.STR_REPLACE_EDITOR).defaultDescription,
    allowRealAbsolutePath: Boolean = false,
) = Tool(
    name = BuiltinToolIds.STR_REPLACE_EDITOR,
    description = description,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("command", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        add("view")
                        add("create")
                        add("str_replace")
                        add("insert")
                    })
                    put(
                        "description",
                        "The commands to run. Allowed options are: `view`, `create`, `str_replace`, `insert`.",
                    )
                })
                put("path", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        if (workspace.remoteEnabled) {
                            if (allowRealAbsolutePath) {
                                "Virtual path under `/workspace` (e.g. `/workspace/file.py` or `/workspace`) or a real absolute path inside the connected remote directory."
                            } else {
                                "Virtual path under `/workspace` (e.g. `/workspace/file.py` or `/workspace`)."
                            }
                        } else {
                            "Absolute path to file or directory, e.g. `/workspace/file.py` or `/workspace`."
                        },
                    )
                })
                put("file_text", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Required parameter of `create` command, with the content of the file to be created.",
                    )
                })
                put("insert_line", buildJsonObject {
                    put("type", "integer")
                    put(
                        "description",
                        "Required parameter of `insert` command. The `new_str` will be inserted AFTER the line `insert_line` of `path`.",
                    )
                })
                put("new_str", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Optional parameter of `str_replace` command containing the new string (if not given, no string will be added). Required parameter of `insert` command containing the string to insert.",
                    )
                })
                put("old_str", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Required parameter of `str_replace` command containing the string in `path` to replace.",
                    )
                })
                put("view_range", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "integer") })
                    put(
                        "description",
                        "Optional parameter of `view` command when `path` points to a file. If none is given, the full file is shown. If provided, the file will be shown in the indicated line number range, e.g. [11, 12] will show lines 11 and 12. Indexing at 1 to start. Setting `[start_line, -1]` shows all lines from `start_line` to the end of the file.",
                    )
                })
            },
            required = listOf("command", "path"),
        )
    },
    // 审批只看用户配置：mutating 命令落在非法路径时由执行层报错，不转 Pending
    needsApproval = { needsApproval(BuiltinToolIds.STR_REPLACE_EDITOR) },
    workspaceIdentity = workspaceToolIdentity(workspace, BuiltinToolIds.STR_REPLACE_EDITOR),
    execute = {
        val params = it.jsonObject
        require(params["view_range"] !is JsonNull) {
            "view_range must be an array of two line numbers. Omit it to use the default range."
        }
        val repo = requireWorkspaceRepo(workspaceRepository)
        val output = executeStrReplaceEditor(
            workspaceId = workspace.id,
            args = StrReplaceEditorArgs(
                command = StrReplaceEditorCommand.parse(params.string("command")),
                path = params.string("path").orEmpty(),
                fileText = params.string("file_text"),
                insertLine = params["insert_line"]?.jsonPrimitive?.intOrNull,
                newStr = params.string("new_str"),
                oldStr = params.string("old_str"),
                viewRange = params["view_range"]?.jsonArray?.map { element ->
                    element.jsonPrimitive.intOrNull
                        ?: error("Invalid `view_range`. It should be a list of two integers.")
                },
            ),
            workspaceRepository = repo,
            filesScope = filesScope,
            remoteEnabled = workspace.remoteEnabled,
            shellReady = workspace.shellReady,
        )
        listOf(UIMessagePart.Text(output))
    },
)

internal fun createGenericSubagentTool(
    host: WorkspaceSubagentHost,
    defaults: GenericSubagentDefaults,
): Tool {
    suspend fun dispatch(args: JsonElement, progress: ToolExecutionContext?): List<UIMessagePart> {
        if (!host.allowGeneric || !host.dispatchCurrent()) {
            return failParts("unavailable", "Subagent dispatch is unavailable.", null, progress)
        }
        return WorkspaceSubagentRunner(
            host.generationHandler, host.settingsStore, host.reminderTransformer, host.context,
        ).run(
            parentConversationId = host.conversationId,
            parentAssistant = host.parentAssistant.withWorkspace(null),
            parentModel = host.parentModel,
            cwd = null,
            harnessMinimal = false,
            allowContext = defaults.allowContext,
            subagentModelId = defaults.modelId,
            subagentCliEffort = defaults.cliEffort,
            args = args,
            childTools = emptyList(),
            toolContext = progress,
            texts = host.texts.withToolNames { it },
            genericCapabilities = defaults.capabilities,
            workerTools = host.workerTools,
            additionalTools = { host.genericTools?.invoke(defaults).orEmpty() },
            dispatchCurrent = host.dispatchCurrent,
        )
    }
    return Tool(
        name = BuiltinToolIds.SUBAGENT,
        description = "Delegate a self-contained task. The worker has no workspace files or chat history. It may use tools enabled by the assistant if its model supports them.",
        parameters = { subagentParameters(defaults.allowContext, withoutWorkspace = true, managed = host.workerTools != null) },
        needsApproval = { defaults.requireApproval },
        execute = { dispatch(it, null) },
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
    persistentBashSessionManager: WorkspacePersistentBashSessionManager?,
    toolRunner: WorkspaceToolRunner?,
    catalog: SubagentCatalogSnapshot,
    filesScope: String?,
    bookStore: BookStore?,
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
            persistentBashSessionManager, toolRunner, null, args, catalog, filesScope, bookStore,
        )
    },
    // 有上下文时发布实时进度 metadata (running -> 终态), 卡片可点开读工作过程
    executeWithContext = { args, toolContext ->
        dispatchSubagent(
            host, workspace, workspaceRepository, cwd,
            persistentBashSessionManager, toolRunner, toolContext, args, catalog, filesScope, bookStore,
        )
    },
)

private suspend fun dispatchSubagent(
    host: WorkspaceSubagentHost,
    workspace: WorkspaceEntity,
    workspaceRepository: WorkspaceRepository?,
    cwd: String?,
    persistentBashSessionManager: WorkspacePersistentBashSessionManager?,
    toolRunner: WorkspaceToolRunner?,
    toolContext: ToolExecutionContext?,
    args: JsonElement,
    catalog: SubagentCatalogSnapshot,
    filesScope: String?,
    bookStore: BookStore?,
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
    val authorization = workspaceToolIdentity(workspace, BuiltinToolIds.SUBAGENT, toolRunner)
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
    return withWorkspaceSubagentTools(
        workspace.id, repo, cwd, filesScope, persistentBashSessionManager,
        bookStore, toolRunner, host.texts, preset, ::loadCurrent,
    ) { snapshot ->
        WorkspaceSubagentRunner(
            generationHandler = host.generationHandler,
            settingsStore = host.settingsStore,
            reminderTransformer = host.reminderTransformer,
            context = host.context,
        ).run(
            parentConversationId = host.conversationId,
            parentAssistant = host.parentAssistant,
            parentModel = host.parentModel,
            cwd = cwd,
            harnessMinimal = workspace.harnessMinimal,
            allowContext = allowContext,
            subagentModelId = if (preset == null) catalog.genericDefaults.modelId else catalog.workspaceModelId,
            subagentCliEffort = catalog.genericDefaults.cliEffort,
            args = args,
            texts = host.texts.withToolNames { it },
            childTools = emptyList(),
            toolContext = toolContext,
            childToolSnapshotProvider = snapshot,
            preset = preset,
            genericCapabilities = catalog.genericDefaults.capabilities,
            workerTools = host.workerTools,
            additionalTools = if (preset == null) {
                { host.genericTools?.invoke(catalog.genericDefaults).orEmpty() }
            } else null,
            dispatchCurrent = host.dispatchCurrent,
        )
    }
}

private fun createShellTool(
    workspace: WorkspaceEntity,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository?,
    defaultCwd: String? = null,
    filesScope: String? = null,
    description: String = BuiltinToolCatalog.require(BuiltinToolIds.WORKSPACE_SHELL).defaultDescription,
) = Tool(
    name = BuiltinToolIds.WORKSPACE_SHELL,
    description = description,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("command", buildJsonObject {
                    put("type", "string")
                    put("description", if (workspace.remoteEnabled) "Shell command to run on the remote computer" else "Shell command to run")
                })
                put("cwd", buildJsonObject {
                    put("type", "string")
                    val baseLabel = if (workspace.remoteEnabled) "connected remote directory" else "workspace files root"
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
                        "Command timeout in seconds. Defaults to 30, max $SHELL_TIMEOUT_MAX_SECONDS."
                    )
                })
            },
            required = listOf("command"),
        )
    },
    needsApproval = { needsApproval(BuiltinToolIds.WORKSPACE_SHELL) },
    workspaceIdentity = workspaceToolIdentity(workspace, BuiltinToolIds.WORKSPACE_SHELL),
    execute = {
        val repo = requireWorkspaceRepo(workspaceRepository)
        val params = it.jsonObject
        val command = params.string("command") ?: error("command is required")
        val rawCwd = params.string("cwd") ?: defaultCwd.orEmpty()
        val cwd = if (workspace.remoteEnabled) rawCwd else me.rerere.workspace.ssh.SshRemotePaths.stripVirtualWorkspacePrefix(rawCwd)
        val timeoutMillis = params.string("timeout")?.toLongOrNull()
            ?.coerceIn(1L, SHELL_TIMEOUT_MAX_SECONDS)
            ?.times(1_000L)
            ?: WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS
        var lockReports = emptyList<LockReport>()
        val result = repo.executeCommand(workspace.id, command, cwd, timeoutMillis, filesScope = filesScope, onBookLocks = { lockReports = it })
        listOf(formatShellResult(result, workspace.promptLanguage(), lockReports))
    },
)

internal fun formatShellResult(
    result: WorkspaceCommandResult,
    language: BookPromptLanguage?,
    lockReports: List<LockReport>,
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
            if (language != null && lockReports.isNotEmpty()) {
                put("book_locks_restored", lockReports.all { it.restored })
                put("book_locks", BookLockPrompts.restored(language, lockReports) { "${WorkspaceManager.ROOTFS_WORKSPACE_DIR}/$it" })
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
    val minimal = workspace.harnessMinimal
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
        minimal -> BuiltinToolIds.BASH.takeIf { parsed.toolEnabled(it) && workspace.hasToolBackend(it) }
        else -> BuiltinToolIds.WORKSPACE_SHELL.takeIf { parsed.toolEnabled(it) && workspace.hasToolBackend(it) }
    }
    val editorTool = if (minimal) BuiltinToolIds.STR_REPLACE_EDITOR else null
    val editorEnabled = editorTool != null && parsed?.toolEnabled(editorTool) == true && workspace.hasToolBackend(editorTool)
    val remoteNonPosix = workspace.remoteEnabled &&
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
        editorEnabled && !phoneLocalOnRemote -> if (onlyMode) {
            "$prefix Use `codemode` with `tools.$editorTool` (command=view and view_range) to read it in chunks."
        } else {
            "$prefix Use `$editorTool` with command=view and view_range to read it in chunks."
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
    val bytes = readRootfsBytesBounded(workspaceId, path, MAX_READ_FILE_BYTES, filesScope)
    currentCoroutineContext()[WorkRun]?.takeIf { it.task.independent }?.checkReviewSource(workspaceId, path, MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
    if (vault != null) {
        val mime = when (path.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> "image/png"
        }
        val handle = vault.stageBytes(bytes, mime)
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
    val uris = filesManager.createChatFilesByByteArrays(listOf(bytes))
    return listOf(
        UIMessagePart.Image(url = uris.first().toString()),
        UIMessagePart.Text(result),
    )
}

/** 写入被定稿锁拒绝：给模型的说明（不带堆栈），JSON 里带 `locked`，工具卡片据此标出“被定稿锁拦下”。 */
private fun lockRefusal(workspace: WorkspaceEntity, error: BookLockedException, path: String): List<UIMessagePart> {
    val language = workspace.promptLanguage() ?: BookPromptLanguage.ZH
    val turn = (BookHistory.currentSource() as? HistorySource.Ai)?.let { "${it.conversationId}/${it.messageId}" }
    return listOf(UIMessagePart.Text(buildJsonObject {
        put("error", BookLockPrompts.refusal(language, error, path, turn))
        put("locked", true)
    }.toString()))
}

private suspend fun WorkspaceRepository.writeToolText(
    workspace: WorkspaceEntity,
    path: String,
    text: String,
    overwrite: Boolean,
    filesScope: String?,
): WorkspaceFileEntry {
    val latest = getById(workspace.id) ?: workspace
    if (latest.remoteEnabled) {
        // Remote workspaces (both direct SSH and synced book) enforce path bounds, filesScope,
        // symlink guards, and case-insensitive `.book` protection inside writeRootfsText.
        return writeRootfsText(latest.id, path, text, overwrite, filesScope)
    }
    require(!me.rerere.workspace.WorkspaceManager.isReservedFileToolPath(path)) {
        "Path is reserved and cannot be accessed by file tools: $path"
    }
    if (latest.bookMode) {
        val relative = filesRelativePath(latest.id, path, filesScope)
        require(relative == null || !me.rerere.workspace.ssh.SshRemotePaths.isProtectedBookStructureRelative(relative)) {
            "$path is maintained by the app and cannot be modified directly with file tools."
        }
        return writeRootfsText(latest.id, path, text, overwrite, filesScope, createMissingParents = true)
    }
    if (!latest.shellReady) {
        return writeRootfsText(latest.id, path, text, overwrite, filesScope, createMissingParents = true)
    }
    return writeTextInRootfs(latest.id, path, text, overwrite, filesScope).also { entry ->
        currentCoroutineContext()[WorkRun]?.files?.written(latest.id, path, text, filesScope, entry)
    }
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

private fun kotlinx.serialization.json.JsonObject.absolutePath(
    name: String,
    remoteEnabled: Boolean = false,
): String {
    val path = string(name)?.replace('\\', '/')?.trim() ?: error("$name is required")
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

private fun JsonObjectBuilder.putPathProperty(
    required: Boolean,
    remoteEnabled: Boolean = false,
    allowRealAbsolutePath: Boolean = false,
) {
    put("path", buildJsonObject {
        put("type", "string")
        val desc = if (remoteEnabled) {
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
