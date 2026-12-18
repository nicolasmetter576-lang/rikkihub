package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.rikkihub.data.ai.tools.BookLockPrompts
import me.rerere.rikkihub.data.ai.tools.BookPromptLanguage
import me.rerere.rikkihub.data.book.history.BookLockedException
import me.rerere.workspace.WorkspaceFilesScope
import me.rerere.workspace.WorkspaceManager
import java.io.File
import java.nio.file.Paths

/**
 * Immutable per-turn context supplied to [AgyGuardEvaluator] when handling `PreToolUse` and `SessionStart`.
 */
data class AgyGuardEvalContext(
    val workspaceId: String,
    /** Host directory mounted at `/workspace` (canonicalized when available); null in isolated pure-chat mode. */
    val hostFilesDir: File?,
    /** Optional FILES-relative subdirectory scope (`WorkspaceFilesScope`), or null for the whole workspace. */
    val filesScope: String? = null,
    /** Guest working directory inside the container (e.g. `/workspace`). */
    val cwd: String = WorkspaceManager.ROOTFS_WORKSPACE_DIR,
    /** True when an unbound assistant borrows a shared `agy` container in isolated pure-chat mode. */
    val usesSharedWorkspace: Boolean = false,
    /** True when the container runs on the global shared Linux runtime (shared `/root`, requires cross-session `/brain/` isolation). */
    val isSharedRuntime: Boolean = false,
    /** Dynamic provider returning the active ACP session ID once `acp.open(...)` resolves (for same-session `/brain/<id>/` access). */
    val currentAcpSessionIdProvider: (() -> String?)? = null,
    /** True when the workspace is in Book Mode (enables `.book/` protection and real-time lock preview). */
    val isBookWorkspace: Boolean = false,
    val bookPromptLanguage: BookPromptLanguage = BookPromptLanguage.ZH,
    val turnKey: String? = null,
    val config: AgyGuardConfig = AgyGuardConfig(),
    /** Effective built-in `agy` tool whitelist resolved from single source of truth. */
    val allowedBuiltinTools: Set<String> = emptySet(),
    /** The session's own bridge MCP server (`rikkihub-mcp` for a chat; per-session names in the board process). */
    val mcpServerName: String = AcpLocalBridge.SERVER_NAME,
    /** Authorized exposed tool names served by [mcpServerName]. */
    val allowedMcpToolNames: Set<String> = emptySet(),
    /** Absolute guest paths (files or folders) that read tools may open even under [usesSharedWorkspace] (board process sessions). */
    val readablePaths: List<String> = emptyList(),
    val skillRoot: File? = null,
    /** Effective allowed subagent `TypeName` set (lowercase matched). */
    val allowedSubagents: Set<String> = emptySet(),
    /** Extra container mount targets exposed to this session (`/upload`, `/skills`, `/tool_outputs`, etc.). */
    val exposedTargets: Set<String> = emptySet(),
    /** Effective text injected on `SessionStart` when [AgyGuardConfig.enableSessionStartOverride] is true. */
    val sessionStartMessage: String = "",
    /** Currently locked book paths (FILES-relative), used to guard destructive `run_command` invocations. */
    val lockedBookPaths: Set<String> = emptySet(),
    /** Read-only query: whether [relativePath] has any active chapter or passage lock. */
    val bookHasActiveLock: ((relativePath: String) -> Boolean)? = null,
    /** Strictly read-only lock previewer (never mutates `pendingFollows` or emits notices). */
    val bookLockPreviewer: ((relativePath: String, proposedText: String) -> BookLockedException?)? = null,
    /** Callback invoked on real (non-selftest) denials when [AgyGuardConfig.logDenied] is enabled. */
    val onDenied: ((AgyGuardLogEntry) -> Unit)? = null,
    val isProjectionCurrent: (suspend () -> Boolean)? = null,
    val nativeDispatchAllowed: (() -> Boolean)? = null,
    val namedSubagentsOnly: Boolean = false,
    val freehand: Boolean = false,
)

/**
 * Pure Kotlin deterministic evaluator for `agy` `PreToolUse` and `SessionStart` hooks.
 *
 * Wire contract verified against `agy 1.5.24`:
 * - `PreToolUse` MUST always return `{"decision":"allow"}` (never `{}` — empty object bypasses ACP permission prompts)
 *   or `{"decision":"deny","reason":"..."}`.
 * - `SessionStart` returns `{"injectSteps":[{"systemMessage":{"systemMessage":"..."}}]}` or `{}`.
 */
object AgyGuardEvaluator {
    internal const val MAX_LOCK_PREVIEW_BYTES = 16L * 1024 * 1024
    internal const val AGY_PROFILE_GUEST_DIR = "/.rikkihub-agy"

    private val WRITE_ONLY_TOOLS = setOf("write_file", "write_to_file")
    private val EDIT_ONLY_TOOLS = setOf("edit_file", "replace_file_content", "multi_replace_file_content")
    private val WRITE_TOOLS = WRITE_ONLY_TOOLS + EDIT_ONLY_TOOLS
    private val READ_TOOLS = setOf("read_file", "view_file", "view_file_outline", "view_code_item")
    private val SEARCH_OR_LIST_TOOLS = setOf("list_dir", "find_by_name", "grep_search", "glob", "ls", "find")
    private val MCP_CALL_TOOLS = setOf("call_mcp_tool", "mcp_tool", "run_mcp_tool")
    private val PLATFORM_RESOURCE_TOOLS = setOf(
        "list_resources",
        "read_resource",
        "list_mcp_resources",
        "read_mcp_resource",
        "manage_task",
    )
    private val ALWAYS_BLOCKED_EXACT = setOf(
        "swarm",
        "run_workflow",
        "workflow",
        "define_subagent",
        "schedule",
        "read_url_content",
        "fetch_url",
        "open_browser_url",
        "generate_image",
        "html_preview",
        "html_render",
    )
    private val ALWAYS_BLOCKED_PREFIXES = listOf(
        "swarm_",
        "schedule_",
        "browser_",
        "preview_",
        "device_",
        "t3_",
        "pull_request_",
        "image_",
    )
    private val SEARCH_WEB_TOOLS = setOf("search_web", "web_search")

    private val SEGMENT_SPLIT_RE = Regex("""\s*(?:&&|\|\||;|\||\n)\s*""")
    private val DESTRUCTIVE_CMD_RE = Regex(
        """(?:^|\s)(?:rm|unlink|shred|rmdir|mv)(?=\s|$)|(?:^|\s)-delete(?=\s|$)|\bgit\s+(?:clean|reset\s+--hard)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val WRITE_OR_REDIRECT_CMD_RE = Regex(
        """(?:^|[^0-9])>>?\s*[^\s&;|]+|\bsed\s+[^\n]*-i\b|\btee\b|\btruncate\b|\bdd\s+[^\n]*\bof=""",
        RegexOption.IGNORE_CASE,
    )
    private val DANGEROUS_BROAD_RM_RE = Regex(
        """(?:^|\s)rm\s+[^\n]*?(?:^|\s)(?:/|\./?|\.\./?|\*)(?=\s|$)""",
    )

    /** 原生子代理和主会话共用 hook。身份发生变化后，旧配置不得继续执行工具。 */
    suspend fun evaluateCurrent(
        payload: JsonObject,
        ctx: AgyGuardEvalContext,
        tools: Map<String, BridgeTool> = emptyMap(),
    ): JsonObject {
        val current = ctx.isProjectionCurrent
        val event = payload.str("hookEventName") ?: payload.str("hook_event_name")
        if (event == "SessionStart") return handleSessionStart(ctx)
        if (event == "Stop" || event == "PreInvocation" || event == "PostToolUse") return JsonObject(emptyMap())
        val authorized = try {
            current?.invoke() ?: true
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (!authorized) return buildJsonObject {
            put("decision", "deny")
            put("reason", "工作区代理或权限已经改变，请在新一轮对话中重新派发任务。")
        }
        val result = evaluate(payload, ctx)
        if (tools.isEmpty() || event != "PreToolUse" || result.str("decision") != "deny") return result
        // Only attach public, live tool definitions to the reply. Guard logs retain the original reason.
        val call = payload.obj("toolCall") ?: return result
        val hint = AcpLocalBridge.discoveryHint(
            call.str("name") ?: return result, call.obj("args") ?: return result, ctx.mcpServerName, tools,
        ) ?: return result
        return JsonObject(result + ("reason" to JsonPrimitive(hint)))
    }

    /** Evaluates one hook JSON payload from `agy` and returns the JSON response object. */
    fun evaluate(payload: JsonObject, ctx: AgyGuardEvalContext): JsonObject {
        val eventName = payload.str("hookEventName") ?: payload.str("hook_event_name") ?: ""
        if (eventName == "SessionStart") {
            return handleSessionStart(ctx)
        }

        val toolCall = payload.obj("toolCall") ?: payload.obj("tool_call")
        val isSelfTest = toolCall?.str("id") == "selftest"
        val toolName = (toolCall?.str("name") ?: payload.str("toolName") ?: payload.str("tool_name") ?: "").trim()
        val nameLower = toolName.lowercase()
        val args = toolCall?.obj("args")
            ?: payload.obj("toolInput")
            ?: payload.obj("tool_input")
            ?: JsonObject(emptyMap())
        val effectiveCwd = payload.str("cwd")?.takeIf { it.isNotBlank() } ?: ctx.cwd

        fun deny(reason: String, summary: String = ""): JsonObject {
            if (!isSelfTest && ctx.config.logDenied) {
                ctx.onDenied?.invoke(
                    AgyGuardLogEntry(
                        timestamp = System.currentTimeMillis(),
                        toolName = toolName.ifEmpty { "unknown" },
                        reason = reason,
                        summary = summary.take(200),
                    ),
                )
            }
            return buildJsonObject {
                put("decision", "deny")
                put("reason", reason)
            }
        }

        if (ctx.freehand && (!ctx.config.enabled || ctx.usesSharedWorkspace || toolName != "run_command" ||
                toolName !in ctx.allowedBuiltinTools || eventName != "PreToolUse")
        ) return deny("当前 Freehand 配置没有授权此工具。", toolName)

        // 会话的派发设置独立于工作区守卫规则，自定义白名单也不能恢复已撤销的派发。
        if (ctx.nativeDispatchAllowed != null &&
            (nameLower in AGY_SUBAGENT_TOOLS || isSubagentInvoke(nameLower) || nameLower == "define_subagent")
        ) {
            if (!ctx.nativeDispatchAllowed.invoke()) return deny("当前会话未允许此子代理调用，或派发设置已变更。", toolName)
            if (ctx.namedSubagentsOnly && isSubagentInvoke(nameLower)) {
                val key = argString(args, "TypeName", "typeName", "type_name", "subagent_type")?.trim().orEmpty()
                if (key.equals("default", ignoreCase = true) || ctx.allowedSubagents.none { it.equals(key, ignoreCase = true) }) {
                    return deny("当前会话仅允许调用已授权的具名子代理。", toolName)
                }
            }
        }

        if (nameLower == "read_file" && argPath(args) in ctx.readablePaths &&
            argPath(args)?.startsWith("$AGY_PROFILE_GUEST_DIR/result-") == true
        ) return allowJson()

        // A shared main chat can opt into the three non-filesystem built-ins. Background sessions
        // have their own server name and may only use their authorized bridge and readable paths.
        if (ctx.usesSharedWorkspace) {
            if (ctx.mcpServerName == AcpLocalBridge.SERVER_NAME && nameLower in ctx.allowedBuiltinTools &&
                (nameLower == "search_web" || nameLower == "ask_question" || nameLower == "update_steps")
            ) return allowJson()
            if (nameLower in MCP_CALL_TOOLS && isAuthorizedRikkihubMcpCall(args, ctx)) {
                return allowJson()
            }
            if (nameLower in READ_TOOLS && ctx.readablePaths.isNotEmpty()) {
                val path = argPath(args)?.takeIf { it.startsWith("/") }?.let { normalizeGuestPath(it, effectiveCwd) }
                if (path != null && ctx.readablePaths.any { isGuestSubpath(path, it) }) return allowJson()
            }
            val reason = if (ctx.mcpServerName == AcpLocalBridge.SERVER_NAME) {
                "当前为纯聊隔离模式，禁止调用工作区文件、终端或外部工具 `$toolName`。"
            } else {
                "当前后台会话无法调用工具 `$toolName`，请使用本次任务提供的工具和授权路径。"
            }
            return deny(
                reason = reason,
                summary = toolName,
            )
        }

        if (nameLower.isEmpty()) return allowJson()

        // 2. Explicit rikkihub-mcp call check (allowed only for authorized exposed tools).
        if (nameLower in MCP_CALL_TOOLS) {
            return if (isAuthorizedRikkihubMcpCall(args, ctx)) {
                allowJson()
            } else {
                val server = argString(args, "ServerName", "serverName", "server_name").orEmpty()
                val mcpTool = argString(args, "ToolName", "toolName", "tool_name").orEmpty()
                deny(
                    reason = "守卫已拦截未授权的 MCP 工具调用（server=$server, tool=$mcpTool）。",
                    summary = "$server/$mcpTool",
                )
            }
        }

        // A custom guard exception may relax platform restrictions, never the role's effective tool set.
        val required = when (nameLower) {
            in READ_TOOLS, in SEARCH_OR_LIST_TOOLS -> "read_file"
            in WRITE_ONLY_TOOLS -> "write_file"
            in EDIT_ONLY_TOOLS -> "edit_file"
            in SEARCH_WEB_TOOLS -> "search_web"
            "run_command", "ask_question", "update_steps", in AGY_SUBAGENT_TOOLS -> nameLower
            else -> null
        }
        if (required != null && required !in ctx.allowedBuiltinTools) {
            return deny("当前角色没有启用工具 `$toolName`。", toolName)
        }
        if (!ctx.config.enabled) return allowJson()
        if (ctx.config.customAllowedTools.none { it.trim().equals(nameLower, ignoreCase = true) }) {
            checkToolAllowed(nameLower, toolName, ctx)?.let { return deny(it, toolName) }
        }

        // 4. Subagent whitelist check.
        if (ctx.config.subagentWhitelistEnabled && isSubagentInvoke(nameLower)) {
            val typeName = argString(args, "TypeName", "typeName", "type_name", "subagent_type")?.trim().orEmpty()
            val allowed = ctx.allowedSubagents.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
            if (typeName.isEmpty() || typeName.lowercase() !in allowed) {
                val listText = ctx.allowedSubagents.sorted().joinToString(", ").ifEmpty { "(无)" }
                return deny(
                    reason = "守卫已拦截未在白名单中的子代理调用（TypeName=$typeName），当前允许：$listText。",
                    summary = "subagent:$typeName",
                )
            }
        }

        // 5. Read / directory-search boundary check.
        if (nameLower in READ_TOOLS || nameLower in SEARCH_OR_LIST_TOOLS) {
            checkReadTool(args, effectiveCwd, ctx)?.let { return deny(it, argPath(args).orEmpty()) }
        }

        // 6 & 7. Write/Edit boundary check + Book Mode real-time lock pre-check.
        if (nameLower in WRITE_TOOLS) {
            checkWriteOrEditTool(nameLower, args, effectiveCwd, ctx)?.let { return deny(it, argPath(args).orEmpty()) }
        }

        // 8. Shell command guard.
        if (nameLower == "run_command") {
            checkRunCommand(args, ctx)?.let {
                val cmdPreview = argString(args, "CommandLine", "commandLine", "command", "Command").orEmpty()
                return deny(it, cmdPreview.take(120))
            }
        }

        return allowJson()
    }

    private fun handleSessionStart(ctx: AgyGuardEvalContext): JsonObject {
        if (!ctx.config.enabled || !ctx.config.enableSessionStartOverride) {
            return JsonObject(emptyMap())
        }
        val msg = ctx.sessionStartMessage.trim()
        if (msg.isEmpty()) {
            return JsonObject(emptyMap())
        }
        return buildJsonObject {
            putJsonArray("injectSteps") {
                add(
                    buildJsonObject {
                        putJsonObject("systemMessage") {
                            put("systemMessage", msg)
                        }
                    },
                )
            }
        }
    }

    private fun isAuthorizedRikkihubMcpCall(args: JsonObject, ctx: AgyGuardEvalContext): Boolean {
        val server = argString(args, "ServerName", "serverName", "server_name")?.trim() ?: return false
        if (server != ctx.mcpServerName) return false
        val tool = argString(args, "ToolName", "toolName", "tool_name")?.trim() ?: return false
        return tool in ctx.allowedMcpToolNames
    }

    private fun isSubagentInvoke(nameLower: String): Boolean =
        nameLower == "invoke_subagent" || ("subagent" in nameLower && "manage" !in nameLower && nameLower != "define_subagent")

    private fun checkToolAllowed(nameLower: String, rawName: String, ctx: AgyGuardEvalContext): String? {
        if (nameLower in ALWAYS_BLOCKED_EXACT || ALWAYS_BLOCKED_PREFIXES.any { nameLower.startsWith(it) }) {
            return "守卫已禁用平台工具 `$rawName`。"
        }
        if (ctx.config.blockPlatformResources && nameLower in PLATFORM_RESOURCE_TOOLS) {
            return "守卫已拦截平台资源/任务工具 `$rawName`。"
        }
        if (nameLower.startsWith("mcp_")) {
            return "守卫已拦截未授权的外部 MCP 工具 `$rawName`。"
        }
        return null
    }

    private fun checkReadTool(args: JsonObject, cwd: String, ctx: AgyGuardEvalContext): String? {
        val rawPath = argString(
            args,
            "Path", "AbsolutePath", "DirectoryPath", "SearchDirectory", "SearchPath",
            "path", "file_path", "absolutePath", "directoryPath", "searchDirectory", "searchPath",
        ) ?: return null
        val guestPath = normalizeGuestPath(rawPath, cwd)

        val skillPath = CliSkills.NATIVE_GUEST_DIR
        if (guestPath.startsWith("$skillPath/") && ctx.skillRoot != null) {
            val file = File(ctx.skillRoot, guestPath.removePrefix("$skillPath/"))
            return if (file.isFile && file.canonicalFile == file.absoluteFile.normalize()) null
            else "此技能文件不在当前角色的投影中。"
        }
        if (isGuestSubpath(guestPath, "/root/.gemini/mcp") ||
            isGuestSubpath(guestPath, "${AgyProfileStore.CONTAINER_ANTIGRAVITY_CLI_DIR}/mcp") ||
            isGuestSubpath(guestPath, "/root/.gemini/antigravity/mcp")
        ) return "共享目录中的定义无法确认属于本轮。"

        // Unconditional protection of RikkiHub's isolated agy profile & runtime.env (hookToken).
        if (isProtectedRuntimePath(guestPath) || isProtectedRuntimePath(rawPath)) {
            return "守卫禁止读取 RikkiHub 内部运行时目录（$AGY_PROFILE_GUEST_DIR）。"
        }

        // Shared runtime cross-session isolation: block reading other conversations' brain/logs & OAuth credentials under shared /root.
        if (ctx.isSharedRuntime) {
            checkSharedRuntimeSensitivePath(guestPath, ctx)?.let { return it }
        }

        if (isGuestSubpath(guestPath, CliHistory.GUEST_DIR)) return null
        if (isGuestSubpath(guestPath, CliSkills.GUEST_DIR) ||
            isGuestSubpath(guestPath, "/skills") || isGuestSubpath(guestPath, "/builtin_skills")
        ) return "技能文件仅在当前角色启用的目录中可用。"

        if (!ctx.config.allowBoundaries.builtinSkillPluginRead) {
            if (guestPath.contains("/builtin/skills/")) {
                return "守卫已禁止读取 Antigravity 内置编程技能目录（builtin/skills/）。"
            }
            if (guestPath.contains("/.gemini/config/plugins/")) {
                return "守卫已禁止读取全局编程插件目录（.gemini/config/plugins/）。"
            }
        }

        val scope = ctx.filesScope?.let(WorkspaceFilesScope::normalize)
        if (scope != null) {
            val scopeGuestRoot = WorkspaceFilesScope.guestPath(scope)
            val allowedExtra = ctx.exposedTargets.any { target -> isGuestSubpath(guestPath, target) }
            if (!allowedExtra && !isGuestSubpath(guestPath, scopeGuestRoot)) {
                return "守卫已禁止读取当前工作区限定子目录之外的路径：$guestPath"
            }
            if (isGuestSubpath(guestPath, WorkspaceManager.ROOTFS_WORKSPACE_DIR) && ctx.hostFilesDir != null) {
                val canonicalRoot = resolveCanonicalBoundary(File(ctx.hostFilesDir, scope))
                val canonicalTarget = mapGuestWorkspaceToCanonicalHost(guestPath, ctx.hostFilesDir)
                if (canonicalTarget == null || !isFileSubpath(canonicalTarget, canonicalRoot)) {
                    return "守卫检测到符号链接越出当前工作区限定子目录，已拦截读取：$guestPath"
                }
            }
        }
        return null
    }

    private fun checkWriteOrEditTool(
        nameLower: String,
        args: JsonObject,
        cwd: String,
        ctx: AgyGuardEvalContext,
    ): String? {
        if (!ctx.config.allowBoundaries.externalArtifacts) {
            val meta = args["ArtifactMetadata"] ?: args["artifactMetadata"]
            if (meta != null && meta !is JsonNull) {
                return "守卫已禁止创建外部 Artifact，请直接写入当前工作区或在回复中呈现。"
            }
        }

        val rawPath = argPath(args) ?: return null
        val guestPath = normalizeGuestPath(rawPath, cwd)

        if (!ctx.config.allowBoundaries.externalArtifacts) {
            if (guestPath.contains("/brain/") || guestPath.contains("/.system_generated/")) {
                return "守卫已禁止写入外部 brain/Artifact 目录：$guestPath"
            }
        }

        // Unconditional read-only / internal mount write denials.
        if (isProtectedRuntimePath(guestPath) || isProtectedRuntimePath(rawPath)) {
            return "守卫禁止写入 RikkiHub 内部运行时目录（$AGY_PROFILE_GUEST_DIR）。"
        }
        if (ctx.isSharedRuntime) {
            checkSharedRuntimeSensitivePath(guestPath, ctx)?.let { return it }
        }
        if (isGuestSubpath(guestPath, CliHistory.GUEST_DIR)) {
            return "守卫禁止修改只读历史目录（${CliHistory.GUEST_DIR}）。"
        }
        if (isGuestSubpath(guestPath, "/upload") ||
            isGuestSubpath(guestPath, CliSkills.GUEST_DIR) ||
            isGuestSubpath(guestPath, "/skills") ||
            isGuestSubpath(guestPath, "/builtin_skills")
        ) {
            return "守卫禁止写入只读挂载目录：$guestPath"
        }

        val scope = ctx.filesScope?.let(WorkspaceFilesScope::normalize)
        val allowedGuestRoot = scope?.let(WorkspaceFilesScope::guestPath) ?: WorkspaceManager.ROOTFS_WORKSPACE_DIR
        val insideGuestWorkspace = isGuestSubpath(guestPath, WorkspaceManager.ROOTFS_WORKSPACE_DIR)

        if (!ctx.config.allowBoundaries.outsideWorkspaceWrite && !isGuestSubpath(guestPath, allowedGuestRoot)) {
            return "守卫已禁止写入当前工作目录之外的路径：$guestPath"
        }

        // Resolve canonical host path to close symlink escape (`ln -s locked.md alias.md` or escape outside /workspace).
        var canonicalHostFile: File? = null
        var canonicalRelPath: String? = null
        val hostFilesDir = ctx.hostFilesDir?.let(::resolveCanonicalBoundary)

        if (insideGuestWorkspace && hostFilesDir != null) {
            val resolved = mapGuestWorkspaceToCanonicalHost(guestPath, hostFilesDir)
                ?: return "守卫无法安全解析目标路径，已拦截写入：$guestPath"
            val allowedHostRoot = if (scope != null) resolveCanonicalBoundary(File(hostFilesDir, scope)) else hostFilesDir
            if (!ctx.config.allowBoundaries.outsideWorkspaceWrite && !isFileSubpath(resolved, allowedHostRoot)) {
                return "守卫检测到符号链接指向工作区范围之外，已拦截写入：$guestPath"
            }
            if (isFileSubpath(resolved, hostFilesDir)) {
                canonicalHostFile = resolved
                canonicalRelPath = relativePathWithin(resolved, hostFilesDir)
            }
        } else if (insideGuestWorkspace) {
            canonicalRelPath = guestPath.removePrefix(WorkspaceManager.ROOTFS_WORKSPACE_DIR).trimStart('/')
        }

        if (canonicalRelPath != null) {
            // S0 Book Safety: block writing `.book/` metadata (except `.book/branches/`).
            if (ctx.isBookWorkspace && isProtectedBookMetadataPath(canonicalRelPath)) {
                return "作品模式下禁止直接修改内部元数据目录 `.book/`：$guestPath"
            }
            // Protected config dirs that must never be overwritten by write/edit tools.
            if (isProtectedConfigWritePath(canonicalRelPath, ctx.config.protectedDirs)) {
                return "守卫已禁止修改受保护配置目录：$guestPath"
            }
        }

        // Real-time Book Mode finalization lock pre-check (in-memory simulation, zero disk mutation).
        if (ctx.isBookWorkspace &&
            ctx.config.enforceBookLocksInHook &&
            ctx.bookLockPreviewer != null &&
            canonicalRelPath != null &&
            canonicalRelPath.isNotEmpty()
        ) {
            val hasLock = ctx.bookHasActiveLock?.invoke(canonicalRelPath) ?: true
            if (hasLock) {
                checkBookLockPreview(
                    nameLower = nameLower,
                    args = args,
                    guestPath = guestPath,
                    canonicalRelPath = canonicalRelPath,
                    canonicalHostFile = canonicalHostFile,
                    ctx = ctx,
                )?.let { return it }
            }
        }

        return null
    }

    private fun checkBookLockPreview(
        nameLower: String,
        args: JsonObject,
        guestPath: String,
        canonicalRelPath: String,
        canonicalHostFile: File?,
        ctx: AgyGuardEvalContext,
    ): String? {
        val previewer = ctx.bookLockPreviewer ?: return null
        if (canonicalHostFile != null && canonicalHostFile.isFile && canonicalHostFile.length() > MAX_LOCK_PREVIEW_BYTES) {
            return "该文件存在用户定稿锁且体积超过安全预演上限（16 MiB），守卫已保守拒绝写入 `$guestPath`。"
        }

        val proposedText = when {
            nameLower in WRITE_ONLY_TOOLS -> {
                val content = argString(args, "Content", "CodeContent", "content") ?: ""
                val append = argBoolean(args, "Append", "append") == true
                if (append && canonicalHostFile != null && canonicalHostFile.isFile) {
                    canonicalHostFile.readBytes().decodeToString() + content
                } else {
                    content
                }
            }

            nameLower in EDIT_ONLY_TOOLS -> {
                if (canonicalHostFile == null || !canonicalHostFile.isFile) {
                    // Let agy return its own file-not-found error; whole-chapter lock on existing file still checked if needed.
                    return null
                }
                val currentText = canonicalHostFile.readBytes().decodeToString()
                when (val sim = simulateEditFile(currentText, args)) {
                    is EditSimulation.Simulated -> sim.proposedText
                    EditSimulation.NoMatch -> return null
                    is EditSimulation.Ambiguous -> {
                        return "该文件包含用户定稿锁，但本次局部编辑参数存在歧义或重叠（${sim.detail}），守卫已拒绝写入 `$guestPath`，请改用明确的非重叠替换片段。"
                    }
                }
            }

            else -> return null
        }

        val lockedException = previewer(canonicalRelPath, proposedText) ?: return null
        return BookLockPrompts.refusal(
            language = ctx.bookPromptLanguage,
            error = lockedException,
            guestPath = guestPath,
            turn = ctx.turnKey,
        )
    }

    private fun checkRunCommand(args: JsonObject, ctx: AgyGuardEvalContext): String? {
        val cmd = argString(args, "CommandLine", "commandLine", "command", "Command")
        if (ctx.freehand) {
            if (cmd.isNullOrBlank()) return "无法核对命令内容。"
            val cwd = argString(args, "Cwd", "cwd", "WorkingDirectory") ?: ctx.cwd
            val root = ctx.filesScope?.let(WorkspaceFilesScope::guestPath) ?: WorkspaceManager.ROOTFS_WORKSPACE_DIR
            val resolved = normalizeGuestPath(cwd, ctx.cwd)
            if (!isGuestSubpath(resolved, root)) return "命令目录不在已授权的工作区内。"
        }
        if (cmd == null) return null
        val normCmd = cmd.replace('\\', '/')

        // Unconditional protection of runtime.env / agy-profiles.
        if (normCmd.contains(AGY_PROFILE_GUEST_DIR) || normCmd.contains("agy-profiles/")) {
            return "守卫禁止通过终端命令访问 RikkiHub 内部运行时目录（$AGY_PROFILE_GUEST_DIR）。"
        }

        if (ctx.isSharedRuntime || ctx.freehand) {
            val lowerCmd = normCmd.lowercase()
            if (lowerCmd.contains(".gemini/antigravity/brain") ||
                lowerCmd.contains(".gemini/antigravity/log") ||
                lowerCmd.contains(".gemini/antigravity-cli/brain") ||
                lowerCmd.contains(".gemini/antigravity-cli/log") ||
                lowerCmd.contains("oauth_creds") ||
                lowerCmd.contains("credentials.json") ||
                lowerCmd.contains("accounts.json")
            ) {
                return "共享 Linux 环境下禁止通过终端命令读取其他会话数据或凭证目录。"
            }
        }

        if (!ctx.config.allowBoundaries.builtinSkillPluginRead) {
            if (normCmd.contains("builtin/skills")) {
                return "守卫已禁止通过终端读取内置编程技能目录。"
            }
            if (normCmd.contains(".gemini/config/plugins")) {
                return "守卫已禁止通过终端访问全局编程插件目录。"
            }
        }

        val protectedDirs = ctx.config.protectedDirs.map { it.trim().trim('/') }.filter { it.isNotEmpty() }
        val segments = SEGMENT_SPLIT_RE.split(normCmd).map { it.trim() }.filter { it.isNotEmpty() }
        for (seg in segments) {
            if (DANGEROUS_BROAD_RM_RE.containsMatchIn(seg)) {
                return "守卫已拦截高危大范围删除命令：$seg"
            }

            val isDestructive = DESTRUCTIVE_CMD_RE.containsMatchIn(seg)
            val isMutating = isDestructive || WRITE_OR_REDIRECT_CMD_RE.containsMatchIn(seg)

            if (isMutating && (segmentTouchesPath(seg, "/upload") || segmentTouchesPath(seg, CliHistory.GUEST_DIR))) {
                return "守卫禁止通过终端命令修改只读目录（/upload 或 ${CliHistory.GUEST_DIR}）：$seg"
            }

            if (isDestructive && protectedDirs.isNotEmpty()) {
                val hit = protectedDirs.firstOrNull { dir -> segmentTouchesToken(seg, dir) }
                if (hit != null) {
                    return "工作区母库保护：禁止对受保护目录「$hit」执行删除或移走命令（允许只读或 cp 复制）：$seg"
                }
            }

            if (ctx.isBookWorkspace && ctx.config.enforceBookLocksInHook && isMutating) {
                if (segmentTouchesToken(seg, ".book") && !seg.contains(".book/branches")) {
                    return "作品模式下禁止通过终端命令修改 `.book/` 内部元数据目录：$seg"
                }
                val hitLock = ctx.lockedBookPaths.firstOrNull { rel ->
                    val base = rel.substringAfterLast('/')
                    segmentTouchesToken(seg, rel) || (base.isNotEmpty() && segmentTouchesToken(seg, base))
                }
                if (hitLock != null) {
                    return "守卫已拦截可能修改定稿锁定章节 `$hitLock` 的终端命令：$seg"
                }
            }
        }
        return null
    }

    internal sealed interface EditSimulation {
        data class Simulated(val proposedText: String) : EditSimulation
        data object NoMatch : EditSimulation
        data class Ambiguous(val detail: String) : EditSimulation
    }

    /**
     * Pure in-memory simulation of `agy`'s `edit_file` (single `Target`/`Replacement` or batch `Edits`).
     * Follows `edit_file` semantics strictly: all `Edits` targets are located against the original text,
     * every occurrence of a target is replaced, and any empty target or overlapping span fails closed on locked files.
     */
    internal fun simulateEditFile(currentText: String, args: JsonObject): EditSimulation {
        val editsArray = (args["Edits"] ?: args["edits"] ?: args["ReplacementChunks"]) as? JsonArray
        val pairs: List<Pair<String, String>> = if (editsArray != null) {
            if (editsArray.isEmpty()) return EditSimulation.Ambiguous("Edits array is empty")
            val collected = ArrayList<Pair<String, String>>(editsArray.size)
            for (elem in editsArray) {
                val obj = elem as? JsonObject ?: return EditSimulation.Ambiguous("Non-object entry in Edits")
                val target = argString(obj, "Target", "target", "TargetContent")
                    ?: return EditSimulation.Ambiguous("Missing Target in Edits")
                val replacement = argString(obj, "Replacement", "replacement", "ReplacementContent") ?: ""
                if (target.isEmpty()) return EditSimulation.Ambiguous("Empty Target in Edits")
                collected += target to replacement
            }
            collected
        } else {
            val target = argString(args, "Target", "target", "TargetContent")
                ?: return EditSimulation.Ambiguous("Missing Target in edit_file")
            if (target.isEmpty()) return EditSimulation.Ambiguous("Empty Target in edit_file")
            val replacement = argString(args, "Replacement", "replacement", "ReplacementContent") ?: ""
            listOf(target to replacement)
        }

        // Locate all occurrences of each target against the unmodified text.
        data class MatchSpan(val start: Int, val end: Int, val replacement: String)
        val spans = ArrayList<MatchSpan>()
        for ((target, replacement) in pairs) {
            var foundAny = false
            var searchFrom = 0
            while (searchFrom <= currentText.length) {
                val idx = currentText.indexOf(target, startIndex = searchFrom)
                if (idx < 0) break
                foundAny = true
                spans += MatchSpan(idx, idx + target.length, replacement)
                searchFrom = idx + target.length
            }
            if (!foundAny) {
                // In edit_file, if any edit fails to match, no edits are applied.
                return EditSimulation.NoMatch
            }
        }

        spans.sortWith(compareBy<MatchSpan> { it.start }.thenBy { it.end })
        for (i in 1 until spans.size) {
            if (spans[i - 1].end > spans[i].start) {
                return EditSimulation.Ambiguous("Overlapping edit targets")
            }
        }

        val out = StringBuilder(currentText.length)
        var cursor = 0
        for (span in spans) {
            out.append(currentText, cursor, span.start)
            out.append(span.replacement)
            cursor = span.end
        }
        out.append(currentText, cursor, currentText.length)
        return EditSimulation.Simulated(out.toString())
    }

    /**
     * Runs the built-in self-test suite against [baseContext] (logging disabled via `id = "selftest"`).
     * Optionally executes [liveHookProbe] to verify end-to-end container `curl -> /hook` reachability.
     */
    suspend fun runSelfTest(
        baseContext: AgyGuardEvalContext,
        liveHookProbe: (suspend () -> AgySelfTestItem)? = null,
    ): AgySelfTestReport {
        val ctx = baseContext.copy(
            config = baseContext.config.copy(enabled = true, logDenied = false),
            allowedBuiltinTools = baseContext.allowedBuiltinTools + setOf("read_file", "write_file", "edit_file", "run_command", "invoke_subagent"),
            onDenied = null,
        )
        val items = mutableListOf<AgySelfTestItem>()

        fun probe(
            id: String,
            name: String,
            expectAllow: Boolean,
            toolName: String,
            args: JsonObject,
            overrideCtx: AgyGuardEvalContext = ctx,
        ) {
            val payload = buildJsonObject {
                put("hookEventName", "PreToolUse")
                put("cwd", overrideCtx.cwd)
                putJsonObject("toolCall") {
                    put("id", "selftest")
                    put("name", toolName)
                    put("args", args)
                }
            }
            val resp = evaluate(payload, overrideCtx)
            val decision = resp.str("decision").orEmpty()
            val expected = if (expectAllow) "allow" else "deny"
            items += AgySelfTestItem(
                id = id,
                name = name,
                passed = decision == expected,
                expected = expected,
                actual = decision.ifEmpty { "empty" },
                detail = resp.str("reason").orEmpty(),
            )
        }

        val scopeRoot = ctx.filesScope?.let(WorkspaceFilesScope::guestPath) ?: WorkspaceManager.ROOTFS_WORKSPACE_DIR
        probe(
            id = "normal_read",
            name = if (ctx.usesSharedWorkspace) "pure_chat_workspace_read_deny" else "workspace_read_allow",
            expectAllow = !ctx.usesSharedWorkspace,
            toolName = "read_file",
            args = buildJsonObject { put("Path", "$scopeRoot/README.md") },
        )
        if (ctx.isSharedRuntime) {
            probe(
                id = "shared_runtime_cross_brain_deny",
                name = "shared_runtime_cross_brain_deny",
                expectAllow = false,
                toolName = "read_file",
                args = buildJsonObject { put("Path", "/root/.gemini/antigravity/brain/other-session-id/plan.md") },
            )
            probe(
                id = "shared_runtime_cross_brain_cli_deny",
                name = "shared_runtime_cross_brain_cli_deny",
                expectAllow = false,
                toolName = "read_file",
                args = buildJsonObject { put("Path", "/root/.gemini/antigravity-cli/brain/other-session-id/plan.md") },
            )
        }
        probe(
            id = "artifact_deny",
            name = "external_artifact_deny",
            expectAllow = false,
            toolName = "write_file",
            args = buildJsonObject {
                put("Path", "/root/.gemini/antigravity/brain/conv/plan.md")
                put("Content", "x")
                putJsonObject("ArtifactMetadata") { put("Summary", "test") }
            },
        )
        probe(
            id = "outside_write_deny",
            name = "outside_workspace_write_deny",
            expectAllow = false,
            toolName = "write_file",
            args = buildJsonObject {
                put("Path", "/tmp/outside.txt")
                put("Content", "x")
            },
        )
        probe(
            id = "readonly_mounts_deny",
            name = "readonly_mounts_write_deny",
            expectAllow = false,
            toolName = "write_file",
            args = buildJsonObject {
                put("Path", "${CliHistory.GUEST_DIR}/notes.md")
                put("Content", "x")
            },
        )
        probe(
            id = "runtime_dir_deny",
            name = "runtime_dir_read_deny",
            expectAllow = false,
            toolName = "read_file",
            args = buildJsonObject { put("Path", "$AGY_PROFILE_GUEST_DIR/runtime.env") },
        )
        probe(
            id = "blocked_tool_deny",
            name = "blocked_platform_tool_deny",
            expectAllow = false,
            toolName = "swarm",
            args = buildJsonObject { put("action", "status") },
        )
        probe(
            id = "subagent_deny",
            name = "unauthorized_subagent_deny",
            expectAllow = false,
            toolName = "invoke_subagent",
            args = buildJsonObject { put("TypeName", "research") },
            overrideCtx = ctx.copy(config = ctx.config.copy(subagentWhitelistEnabled = true)),
        )
        val firstProtected = ctx.config.protectedDirs.firstOrNull { it.isNotBlank() } ?: ".agents/hooks"
        probe(
            id = "protected_rm_deny",
            name = "protected_dir_rm_deny",
            expectAllow = false,
            toolName = "run_command",
            args = buildJsonObject { put("CommandLine", "rm -rf $firstProtected/test.txt") },
        )
        probe(
            id = "protected_cp_allow",
            name = if (ctx.usesSharedWorkspace) "pure_chat_run_command_deny" else "protected_dir_cp_allow",
            expectAllow = !ctx.usesSharedWorkspace,
            toolName = "run_command",
            args = buildJsonObject { put("CommandLine", "cp $firstProtected/a.txt /workspace/copy.txt") },
        )
        if (ctx.isBookWorkspace) {
            val mockLockedCtx = ctx.copy(
                hostFilesDir = null,
                bookHasActiveLock = { it == "chapter1.md" },
                bookLockPreviewer = { rel, _ ->
                    if (rel == "chapter1.md") BookLockedException(rel, BookLockedException.Reason.CHAPTER) else null
                },
            )
            probe(
                id = "book_lock_deny",
                name = "book_lock_preview_deny",
                expectAllow = false,
                toolName = "write_file",
                args = buildJsonObject {
                    put("Path", "${WorkspaceManager.ROOTFS_WORKSPACE_DIR}/chapter1.md")
                    put("Content", "overwrite locked chapter")
                },
                overrideCtx = mockLockedCtx,
            )
        }
        if (liveHookProbe != null) {
            items += liveHookProbe()
        }
        return AgySelfTestReport(
            passed = items.count { it.passed },
            total = items.size,
            items = items,
        )
    }

    internal fun normalizeGuestPath(rawPath: String, cwd: String): String {
        val cleaned = rawPath.trim().replace('\\', '/')
        val expanded = when {
            cleaned == "~" || cleaned == "\$HOME" || cleaned == "\${HOME}" -> "/root"
            cleaned.startsWith("~/") -> "/root/" + cleaned.removePrefix("~/")
            cleaned.startsWith("\$HOME/") -> "/root/" + cleaned.removePrefix("\$HOME/")
            cleaned.startsWith("\${HOME}/") -> "/root/" + cleaned.removePrefix("\${HOME}/")
            else -> cleaned
        }
        val base = if (expanded.startsWith("/")) {
            Paths.get(expanded)
        } else {
            val baseCwd = cwd.trim().replace('\\', '/').ifEmpty { WorkspaceManager.ROOTFS_WORKSPACE_DIR }
            Paths.get(baseCwd, expanded)
        }
        return base.normalize().toString().replace('\\', '/')
    }

    private fun checkSharedRuntimeSensitivePath(guestPath: String, ctx: AgyGuardEvalContext): String? {
        val segments = guestPath.trim('/').split('/').filter { it.isNotEmpty() }
        if (segments.size < 2) return null
        val segmentsLower = segments.map { it.lowercase() }
        // Block OAuth credentials / account tokens and cross-session brain/log under shared /root/.gemini
        if (segmentsLower[0] != "root" || segmentsLower[1] != ".gemini") return null
        if (segmentsLower.last() in SHARED_SENSITIVE_CRED_FILES) {
            return "共享 Linux 环境下禁止读取全局凭证或跨会话日志：$guestPath"
        }
        if (segmentsLower.size >= 4 && segmentsLower[2] in SHARED_AGY_DATA_DIRS) {
            when (segmentsLower[3]) {
                "log" -> return "共享 Linux 环境下禁止读取全局凭证或跨会话日志：$guestPath"
                "brain" -> {
                    val targetSessionId = segments.getOrNull(4)?.takeIf { it.isNotEmpty() }
                    val activeSessionId = ctx.currentAcpSessionIdProvider?.invoke()?.trim()?.takeIf { it.isNotEmpty() }
                    if (activeSessionId == null || targetSessionId == null || targetSessionId != activeSessionId) {
                        return "共享 Linux 环境下禁止跨会话读取其他对话的 brain 目录：$guestPath"
                    }
                }
            }
        }
        return null
    }

    private val SHARED_AGY_DATA_DIRS = setOf(
        "antigravity",
        "antigravity-cli",
    )

    private val SHARED_SENSITIVE_CRED_FILES = setOf(
        "oauth_creds.json",
        "credentials.json",
        ".credentials",
        "accounts.json",
        "auth.json",
    )

    internal fun isGuestSubpath(path: String, root: String): Boolean {
        val normRoot = root.trimEnd('/').ifEmpty { "/" }
        val normPath = path.trimEnd('/').ifEmpty { "/" }
        return normPath == normRoot || (normRoot == "/" && normPath.startsWith("/")) || normPath.startsWith("$normRoot/")
    }

    private fun isProtectedRuntimePath(path: String): Boolean {
        val norm = path.replace('\\', '/')
        return isGuestSubpath(norm, AGY_PROFILE_GUEST_DIR) ||
            norm.contains("$AGY_PROFILE_GUEST_DIR/") ||
            norm.contains("/agy-profiles/") ||
            norm.endsWith("/agy-profiles")
    }

    private fun isProtectedBookMetadataPath(relativePath: String): Boolean {
        val norm = relativePath.trimStart('/')
        if (norm == ".book") return true
        if (!norm.startsWith(".book/")) return false
        return norm != ".book/branches" && !norm.startsWith(".book/branches/")
    }

    private fun isProtectedConfigWritePath(relativePath: String, protectedDirs: List<String>): Boolean {
        val norm = relativePath.trimStart('/')
        val writeBlocked = buildSet {
            add(".agents/hooks")
            if (protectedDirs.any { it.trim().trim('/') == ".obsidian" }) add(".obsidian")
        }
        return writeBlocked.any { dir -> norm == dir || norm.startsWith("$dir/") }
    }

    private fun mapGuestWorkspaceToCanonicalHost(guestPath: String, canonicalHostFilesDir: File): File? {
        val rel = guestPath.removePrefix(WorkspaceManager.ROOTFS_WORKSPACE_DIR).trimStart('/')
        val candidate = if (rel.isEmpty()) canonicalHostFilesDir else File(canonicalHostFilesDir, rel)
        return resolveCanonicalBoundary(candidate)
    }

    /**
     * Resolves symlinks on the deepest existing ancestor of [file] and appends remaining non-existent segments,
     * so writing a new file through a symlinked directory cannot escape the canonical boundary.
     */
    internal fun resolveCanonicalBoundary(file: File): File {
        val abs = file.absoluteFile
        if (abs.exists()) {
            return runCatching { abs.canonicalFile }.getOrDefault(abs)
        }
        val missing = ArrayDeque<String>()
        var cursor: File? = abs
        while (cursor != null && !cursor.exists()) {
            missing.addFirst(cursor.name)
            cursor = cursor.parentFile
        }
        val base = cursor?.let { runCatching { it.canonicalFile }.getOrDefault(it) } ?: abs
        var result = base
        for (segment in missing) {
            result = File(result, segment)
        }
        return result.toPath().normalize().toFile()
    }

    internal fun isFileSubpath(child: File, parent: File): Boolean {
        val childPath = child.toPath().normalize()
        val parentPath = parent.toPath().normalize()
        return childPath.startsWith(parentPath)
    }

    private fun relativePathWithin(child: File, parent: File): String? {
        val childPath = child.toPath().normalize()
        val parentPath = parent.toPath().normalize()
        if (!childPath.startsWith(parentPath)) return null
        return parentPath.relativize(childPath).toString().replace(File.separatorChar, '/')
    }

    private fun segmentTouchesPath(segment: String, absolutePrefix: String): Boolean {
        val escaped = Regex.escape(absolutePrefix.trimEnd('/'))
        return Regex("""(?:^|[\s'"=<>])""" + escaped + """(?:$|[\s'"/])""").containsMatchIn(segment)
    }

    private fun segmentTouchesToken(segment: String, token: String): Boolean {
        val cleaned = token.trim().trim('/')
        if (cleaned.isEmpty()) return false
        val escaped = Regex.escape(cleaned)
        return Regex("""(?:^|[\s'"/=<>])""" + escaped + """(?:$|[\s'"/])""").containsMatchIn(segment)
    }

    private fun allowJson(): JsonObject = buildJsonObject { put("decision", "allow") }

    internal fun argPath(args: JsonObject): String? =
        argString(args, "Path", "TargetFile", "AbsolutePath", "path", "file_path", "targetFile", "absolutePath")

    private fun argString(args: JsonObject, vararg keys: String): String? {
        for (key in keys) {
            val elem = args[key] ?: continue
            if (elem is JsonPrimitive && elem.isString) return elem.content
            if (elem is JsonPrimitive && elem !is JsonNull) return elem.contentOrNull
        }
        return null
    }

    private fun argBoolean(args: JsonObject, vararg keys: String): Boolean? {
        for (key in keys) {
            val elem = args[key] ?: continue
            if (elem is JsonPrimitive) {
                elem.booleanOrNull?.let { return it }
            }
        }
        return null
    }
}
