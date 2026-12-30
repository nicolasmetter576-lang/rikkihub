package me.rerere.rikkihub.data.workspace

import me.rerere.common.prompt.PromptTexts
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.tools.BuiltinToolCatalog
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.ai.tools.builtinToolPlaceholders
import me.rerere.rikkihub.data.ai.tools.interpolateToolText
import me.rerere.rikkihub.data.ai.tools.resolveBuiltinToolId
import me.rerere.workspace.ssh.WorkspaceBackendKind

/**
 * 工作区提示/输出截断的纯函数辅助（无 Android 依赖，可 JVM 单测）。
 * 「真实能力」一律来自 [WorkspaceRequestCapabilities]；capabilities == null 时按固定工具清单提示，
 * 供固定 tools 的旧调用方使用。文字都取自提示词模板。
 */

/** 模板占位符：整条「Available tools + Prefer …」块（reminder 默认模板专用）。 */
const val WORKSPACE_TOOLS_PLACEHOLDER = "available_tools"
const val ROOTFS_ENVIRONMENT_PLACEHOLDER = "rootfs_environment"

internal enum class RemotePathStyle {
    POSIX,
    WINDOWS,
    UNKNOWN,
}

internal data class RemotePromptContext(
    val pathStyle: RemotePathStyle,
    val safeDisplayPath: String?,
    val allowRealAbsolutePathInFileTools: Boolean,
)

/** Strict display safety predicate for echoing a configured remote directory path in prompts/snapshots. */
internal fun isSafePromptPath(raw: String?): Boolean {
    if (raw.isNullOrEmpty()) return false
    if (raw != raw.trim()) return false
    if (raw.length > 512) return false
    if ('`' in raw) return false
    if (raw.any { Character.isISOControl(it) }) return false
    return true
}

internal fun inferRemotePathStyle(rawRemotePath: String?): RemotePathStyle {
    if (rawRemotePath.isNullOrBlank()) return RemotePathStyle.UNKNOWN
    val unified = rawRemotePath.replace('\\', '/').trim()
    return when {
        me.rerere.workspace.ssh.SshRemotePaths.isStrictWindowsAbsolutePath(unified) ||
            me.rerere.workspace.ssh.SshRemotePaths.isWindowsDrivePath(unified) -> RemotePathStyle.WINDOWS
        unified.startsWith("/") -> RemotePathStyle.POSIX
        else -> RemotePathStyle.UNKNOWN
    }
}

internal fun buildRemotePromptContext(
    rawRemotePath: String?,
    filesScope: String?,
    hidePath: Boolean = false,
): RemotePromptContext {
    val style = inferRemotePathStyle(rawRemotePath)
    val safeDisplayPath = if (!hidePath && filesScope == null && isSafePromptPath(rawRemotePath)) {
        rawRemotePath
    } else {
        null
    }
    val allowReal = safeDisplayPath != null &&
        !me.rerere.workspace.ssh.SshRemotePaths.hasVirtualNamespaceConflict(safeDisplayPath)
    return RemotePromptContext(
        pathStyle = style,
        safeDisplayPath = safeDisplayPath,
        allowRealAbsolutePathInFileTools = allowReal,
    )
}

internal fun remoteEnvironmentPromptLines(
    context: RemotePromptContext,
    texts: PromptTexts = PromptTexts.ORIGINAL_EN,
): String = buildString {
    if (context.safeDisplayPath != null) {
        appendLine(texts.text("prompt.workspace_remote_directory", "path" to context.safeDisplayPath))
    }
    appendLine(
        texts.text(
            when (context.pathStyle) {
                RemotePathStyle.WINDOWS -> "prompt.workspace_remote_windows"
                RemotePathStyle.POSIX -> "prompt.workspace_remote_posix"
                RemotePathStyle.UNKNOWN -> "prompt.workspace_remote_unknown"
            },
        ),
    )
}

/**
 * 云沙箱环境提示行（方案 A）：
 * - [effectivePublicHost] 非空（活实例且非 LOST 且公网开启）：输出具体主机与 `$SANDBOX_HOST` 预览指引与安全警示；
 * - [effectivePublicHost] 为空但 [publicAccessEnabled] 为 true（首轮尚未懒创建）：输出 `$SANDBOX_HOST` 模板与无鉴权安全警示；
 * - 关闭公网或实例处于 `LOST` 态：不输出公网访问指引。
 */
internal fun sandboxEnvironmentPromptLines(
    workspaceDir: String?,
    effectivePublicHost: String?,
    idleMinutes: Int?,
    autoPause: Boolean,
    publicAccessEnabled: Boolean = !effectivePublicHost.isNullOrBlank(),
): String = buildString {
    val dir = workspaceDir?.takeIf(::isSafePromptPath) ?: me.rerere.workspace.sandbox.SandboxConnectionConfig.DEFAULT_WORKSPACE_DIR
    appendLine("- Workspace runs inside an isolated cloud Linux sandbox (POSIX shell). `/workspace` maps to `$dir` inside the sandbox.")
    if (idleMinutes != null) {
        val behavior = if (autoPause) {
            "pauses automatically after $idleMinutes minutes of inactivity (preserving files)"
        } else {
            "terminates automatically after $idleMinutes minutes of inactivity (deleting all files)"
        }
        appendLine("- Lifecycle: the sandbox $behavior.")
    }
    if (!effectivePublicHost.isNullOrBlank()) {
        appendLine(sandboxPortsLine(effectivePublicHost, idleMinutes, autoPause))
    } else if (publicAccessEnabled) {
        appendLine(sandboxPendingPortsLine(idleMinutes, autoPause))
    }
}

private fun sandboxPortExpiryNote(idleMinutes: Int?, autoPause: Boolean): String =
    if (idleMinutes != null) {
        if (autoPause) {
            "The link stops working when the sandbox pauses after $idleMinutes minutes of inactivity."
        } else {
            "The link stops working and the sandbox is destroyed after $idleMinutes minutes of inactivity."
        }
    } else {
        "The link stops working once the sandbox pauses or expires."
    }

/** 方案 A 公网访问端口指引与风险提示：活实例非 LOST 且实际开启 `publicAccess` 时输出。 */
internal fun sandboxPortsLine(
    effectivePublicHost: String,
    idleMinutes: Int?,
    autoPause: Boolean,
): String {
    val expiryNote = sandboxPortExpiryNote(idleMinutes, autoPause)
    return "- Public port access is enabled for this sandbox (`SANDBOX_HOST=$effectivePublicHost` is injected into shell commands). " +
        "To share a running HTTP server on port `<port>`, give the user `https://<port>-$effectivePublicHost` (or `https://<port>-\$SANDBOX_HOST`). " +
        "Security warning: public sandbox ports have NO authentication—anyone with the URL can access them. Never expose secrets, private data, or admin interfaces. $expiryNote"
}

/** 方案 A 首轮尚未懒创建但已开启 `publicAccess` 时的公网端口模板指引与风险提示。 */
internal fun sandboxPendingPortsLine(
    idleMinutes: Int?,
    autoPause: Boolean,
): String {
    val expiryNote = sandboxPortExpiryNote(idleMinutes, autoPause)
    return "- Public port access is enabled for this sandbox (once the sandbox starts on your first command/write, `SANDBOX_HOST` will be injected into shell commands). " +
        "To share a running HTTP server on port `<port>`, read `\$SANDBOX_HOST` in the shell and give the user `https://<port>-\$SANDBOX_HOST`. " +
        "Security warning: public sandbox ports have NO authentication—anyone with the URL can access them. Never expose secrets, private data, or admin interfaces. $expiryNote"
}

/** 云沙箱专用工具说明（独立于 SSH 远程电脑与 Windows 路径推断）。 */
internal fun sandboxWorkspaceToolDescription(
    stableId: String,
    workspaceDir: String?,
    effectivePublicHost: String?,
    publicAccessEnabled: Boolean = !effectivePublicHost.isNullOrBlank(),
): String? {
    val dir = workspaceDir?.takeIf(::isSafePromptPath) ?: me.rerere.workspace.sandbox.SandboxConnectionConfig.DEFAULT_WORKSPACE_DIR
    return when (stableId) {
        BuiltinToolIds.WORKSPACE_READ_FILE ->
            "Read a file inside the cloud sandbox. Use `/workspace/...` for files in the sandbox workspace directory (`$dir`), or an absolute POSIX path inside the sandbox."
        BuiltinToolIds.WORKSPACE_WRITE_FILE ->
            "Create or overwrite a file inside the cloud sandbox (writes atomically). Use `/workspace/...` for files in `$dir`, or an absolute POSIX path inside the sandbox."
        BuiltinToolIds.WORKSPACE_EDIT_FILE ->
            "Apply targeted text replacements to an existing file inside the cloud sandbox. Use `/workspace/...` or an absolute POSIX path."
        BuiltinToolIds.WORKSPACE_SHELL -> buildString {
            append("Run a POSIX shell command inside the cloud Linux sandbox (starts in `$dir` unless `cwd` is set). ")
            append("Does not support background tasks (`run_in_background` is unavailable on cloud sandboxes). ")
            if (!effectivePublicHost.isNullOrBlank() || publicAccessEnabled) {
                append("Public port access is enabled (`SANDBOX_HOST` is set; preview URL format: `https://<port>-\$SANDBOX_HOST`). ")
            }
            append("{{cwd_clause}}")
        }
        else -> null
    }
}

/** SSH 工作区专用的工具说明；null 表示沿用当前模板里的通用说明。`{{cwd_clause}}` 留给覆写流程填。 */
internal fun remoteWorkspaceToolDescription(
    stableId: String,
    context: RemotePromptContext,
    texts: PromptTexts = PromptTexts.ORIGINAL_EN,
): String? {
    val realPathNote = if (context.allowRealAbsolutePathInFileTools) {
        texts.text("prompt.workspace_remote_real_path_note")
    } else {
        ""
    }
    return when (stableId) {
        BuiltinToolIds.WORKSPACE_READ_FILE ->
            texts.text("prompt.workspace_remote_read_file", "real_path_note" to realPathNote)
        BuiltinToolIds.WORKSPACE_WRITE_FILE ->
            texts.text("prompt.workspace_remote_write_file", "real_path_note" to realPathNote)
        BuiltinToolIds.WORKSPACE_EDIT_FILE ->
            texts.text("prompt.workspace_remote_edit_file", "real_path_note" to realPathNote)
        BuiltinToolIds.WORKSPACE_SHELL -> texts.text(
            "prompt.workspace_remote_shell",
            "shell_note" to texts.text(
                when (context.pathStyle) {
                    RemotePathStyle.WINDOWS -> "prompt.workspace_remote_shell_windows_note"
                    RemotePathStyle.POSIX -> "prompt.workspace_remote_shell_posix_note"
                    RemotePathStyle.UNKNOWN -> "prompt.workspace_remote_shell_unknown_note"
                },
            ),
        )
        BuiltinToolIds.BASH -> texts.text("prompt.workspace_remote_bash")
        else -> null
    }
}

/** 单个已启用工具的提示行，使用 wire 名（Override 后真实发出的名字）。 */
private fun toolLine(
    stableId: String,
    wireName: String,
    remoteContext: RemotePromptContext?,
    texts: PromptTexts,
): String {
    val key = when (stableId) {
        BuiltinToolIds.WORKSPACE_LIST_FILES -> "list_files"
        BuiltinToolIds.WORKSPACE_SEARCH -> "search"
        BuiltinToolIds.WORKSPACE_READ_FILE -> "read_file"
        BuiltinToolIds.WORKSPACE_WRITE_FILE -> "write_file"
        BuiltinToolIds.WORKSPACE_EDIT_FILE -> "edit_file"
        BuiltinToolIds.WORKSPACE_SHELL -> "shell"
        BuiltinToolIds.WORKSPACE_SHELL_OUTPUT -> return "  - `$wireName`: Read incremental stdout/stderr from a local background shell command."
        BuiltinToolIds.WORKSPACE_SHELL_KILL -> return "  - `$wireName`: Stop a running local background shell command and its child processes."
        BuiltinToolIds.SUBAGENT -> "subagent"
        BuiltinToolIds.CODEMODE -> return texts.text("prompt.workspace_line_codemode", "name" to wireName)
        else -> return "  - `$wireName`"
    }
    if (remoteContext == null) return texts.text("prompt.workspace_line_$key", "name" to wireName)
    val realPathNote = if (remoteContext.allowRealAbsolutePathInFileTools) {
        texts.text("prompt.workspace_remote_line_real_path_note")
    } else {
        ""
    }
    return texts.text("prompt.workspace_remote_line_$key", "name" to wireName, "real_path_note" to realPathNote)
}

private fun preferLine(
    shell: String?,
    editor: String?,
    remoteContext: RemotePromptContext?,
    texts: PromptTexts,
): String {
    val tasks = texts.text(
        if (remoteContext != null && remoteContext.pathStyle != RemotePathStyle.POSIX) {
            "prompt.workspace_prefer_tasks_remote"
        } else {
            "prompt.workspace_prefer_tasks_unix"
        },
    )
    return when {
        shell != null && editor != null ->
            texts.text("prompt.workspace_prefer_both", "shell" to shell, "editor" to editor, "tasks" to tasks)
        shell != null -> texts.text("prompt.workspace_prefer_shell", "shell" to shell, "tasks" to tasks)
        editor != null -> texts.text("prompt.workspace_prefer_editor", "editor" to editor)
        else -> ""
    }
}

/** 没有能力快照的旧调用方按这份固定清单提示。 */
private val LEGACY_TOOL_IDS = listOf(
    BuiltinToolIds.WORKSPACE_READ_FILE,
    BuiltinToolIds.WORKSPACE_WRITE_FILE,
    BuiltinToolIds.WORKSPACE_EDIT_FILE,
    BuiltinToolIds.WORKSPACE_SHELL,
    BuiltinToolIds.SUBAGENT,
)

/**
 * 「Available tools」整块（含标题行与 Prefer 行）。
 * - 非 null：按 [WorkspaceRequestCapabilities.availableToolNames] 的真实 wire 名渲染；
 *   空表（全关）不推荐任何工具，仅输出一行说明。
 */
internal fun availableWorkspaceToolsBlock(
    capabilities: WorkspaceRequestCapabilities?,
    remoteContextOverride: RemotePromptContext? = null,
    shellReadyOverride: Boolean? = null,
    texts: PromptTexts = PromptTexts.ORIGINAL_EN,
): String {
    val isSandbox = capabilities?.isSandbox == true
    val remoteContext = remoteContextOverride ?: if (capabilities?.isSsh == true) {
        buildRemotePromptContext(capabilities.remotePath, capabilities.filesScope)
    } else {
        null
    }
    val shellReady = remoteContext != null || isSandbox || (shellReadyOverride ?: capabilities?.shellReady ?: true)
    val names = capabilities?.availableToolNames
        ?: LEGACY_TOOL_IDS.filter { shellReady || it != BuiltinToolIds.WORKSPACE_SHELL }.associateWith { it }
    val ordered = LinkedHashSet<String>().apply {
        addAll(WorkspaceRequestCapabilities.READBACK_TOOL_IDS)
        add(BuiltinToolIds.WORKSPACE_WRITE_FILE)
        add(BuiltinToolIds.SUBAGENT)
        addAll(names.keys)
    }
    val lines = ordered.mapNotNull { stableId ->
        names[stableId]?.let { toolLine(stableId, it, remoteContext, texts) }
    }
    val codemodeWire = capabilities?.codemodeWireName
    if (lines.isEmpty() && codemodeWire == null) return texts.text("prompt.workspace_tools_none")
    return buildString {
        appendLine(texts.text("prompt.workspace_tools_header"))
        lines.forEach { appendLine(it) }
        if (codemodeWire != null && BuiltinToolIds.CODEMODE !in names) {
            appendLine(toolLine(BuiltinToolIds.CODEMODE, codemodeWire, remoteContext, texts))
        }
        append(
            preferLine(
                shell = names[BuiltinToolIds.BASH] ?: names[BuiltinToolIds.WORKSPACE_SHELL],
                editor = names[BuiltinToolIds.WORKSPACE_EDIT_FILE],
                remoteContext = remoteContext,
                texts = texts,
            ),
        )
    }.trimEnd()
}

/**
 * 挂载目标提示行。
 * [canReadFiles] = capabilities.hasReadbackTool：没有可用读/编辑/shell 工具时，
 * 挂载行不指引「读文件」，只说挂载存在 —— 不虚构可回读能力。
 */
fun workspaceMountPromptLines(
    exposedTargets: Set<String>,
    canReadFiles: Boolean,
    capabilities: WorkspaceRequestCapabilities? = null,
    remoteEnabled: Boolean = capabilities?.remoteEnabled == true,
    texts: PromptTexts = PromptTexts.ORIGINAL_EN,
): String = buildString {
    append(deviceDirectoryPromptLines(exposedTargets, texts))
    val skillWireName = if (capabilities != null) capabilities.useSkillWireName else BuiltinToolIds.USE_SKILL
    if ("/skills" in exposedTargets) {
        appendLine(
            when {
                canReadFiles -> texts.text("prompt.workspace_mount_skills")
                skillWireName != null ->
                    texts.text("prompt.workspace_mount_skills_unreadable_tool", "name" to skillWireName)
                else -> texts.text("prompt.workspace_mount_skills_unreadable")
            },
        )
    } else if (skillWireName != null) {
        appendLine(texts.text("prompt.workspace_mount_skills_tool", "name" to skillWireName))
    }
    append(builtinSkillsMountGuidance(exposedTargets, capabilities?.shellReady ?: true, texts))
    appendLine(
        texts.text(
            when {
                "/upload" !in exposedTargets -> "prompt.workspace_mount_upload_none"
                canReadFiles -> "prompt.workspace_mount_upload"
                else -> "prompt.workspace_mount_upload_unreadable"
            },
        ),
    )
    if (WorkspaceRequestCapabilities.TOOL_OUTPUTS_GUEST_PATH in exposedTargets) {
        val readbackId = if (capabilities != null) {
            capabilities.readbackStableId
        } else {
            // 远程 shell 访问不到手机本地的 /tool_outputs，只能用读取工具
            (if (remoteEnabled) BuiltinToolIds.WORKSPACE_READ_FILE else BuiltinToolIds.WORKSPACE_SHELL)
                .takeIf { canReadFiles }
        }
        if (readbackId == null) {
            appendLine(
                texts.text(
                    if (remoteEnabled) "prompt.workspace_mount_outputs_remote_unreadable"
                    else "prompt.workspace_mount_outputs_unreadable",
                ),
            )
        } else {
            val guidance = texts.text(
                when (readbackId) {
                    BuiltinToolIds.WORKSPACE_SHELL, BuiltinToolIds.BASH -> "prompt.workspace_mount_outputs_by_shell"
                    BuiltinToolIds.WORKSPACE_READ_FILE -> "prompt.workspace_mount_outputs_by_reader"
                    else -> "prompt.workspace_mount_outputs_by_result"
                },
            )
            appendLine(
                if (remoteEnabled) {
                    val logs = if ("/subagent_runs" in exposedTargets) {
                        texts.text("prompt.workspace_mount_outputs_logs")
                    } else {
                        ""
                    }
                    texts.text("prompt.workspace_mount_outputs_remote", "guidance" to guidance, "logs" to logs)
                } else {
                    texts.text("prompt.workspace_mount_outputs", "guidance" to guidance)
                },
            )
        }
    }
}

/** Fixed confinement line: only the selected directory exists under `/workspace`. */
fun workspaceScopePromptLine(
    filesScope: String,
    remoteEnabled: Boolean = false,
    texts: PromptTexts = PromptTexts.ORIGINAL_EN,
): String = texts.text(
    if (remoteEnabled) "prompt.workspace_scope_remote" else "prompt.workspace_scope",
    "path" to me.rerere.workspace.WorkspaceFilesScope.guestPath(filesScope),
) + "\n"

/** Management read-only guidance, not an OS/PRoot write restriction. Only actual exposure. */
fun builtinSkillsMountGuidance(
    exposedTargets: Set<String>,
    shellReady: Boolean = true,
    texts: PromptTexts = PromptTexts.ORIGINAL_EN,
): String {
    if ("/builtin_skills" !in exposedTargets) return ""
    val policy = texts.text(
        if (shellReady) "prompt.workspace_mount_builtin_skills_shell_policy"
        else "prompt.workspace_mount_builtin_skills_policy",
    )
    return texts.text("prompt.workspace_mount_builtin_skills", "policy" to policy) + "\n"
}

/** Only validated guest aliases, never source host paths. */
fun deviceDirectoryPromptLines(
    exposedTargets: Set<String>,
    texts: PromptTexts = PromptTexts.ORIGINAL_EN,
): String {
    val paths = exposedTargets.filter { it.matches(Regex("/device/[a-z][a-z0-9_-]{0,31}")) }.sorted()
    if (paths.isEmpty()) return ""
    return texts.text("prompt.workspace_mount_device", "paths" to paths.joinToString(", ") { "`$it`" }) + "\n"
}

/** 本机 Linux 环境的 CPU 架构。应用只安装 arm64 与 x86_64 的系统，其余架构不写进提示。 */
internal val deviceCpuArch: String? = when (val arch = System.getProperty("os.arch")) {
    "aarch64", "x86_64" -> arch
    "amd64" -> "x86_64"
    else -> null
}

/**
 * workspace reminder 组装的唯一入口（transformer 与测试共用）。
 * [capabilities] 非 null → 真实快照（wire 名清单 + 挂载可见性 + 回读措辞）；
 *
 * 用户自定义 systemPrompt 不强制投影：模板里没有 {{available_tools}} 就只替换原占位符。
 */
/**
 * `{{rootfs_environment}}` 的内容：Rootfs 实际使用的 shell、发行版与 CPU 架构，每项一行（以换行结尾）；未知时为空。
 * 写进提示是为了让模型按实际环境写命令（Alpine 没有 bash、用 apk）、下载能运行的程序。
 */
fun rootfsEnvironmentPromptLines(
    environment: me.rerere.workspace.RootfsEnvironment?,
    arch: String? = null,
    texts: PromptTexts = PromptTexts.ORIGINAL_EN,
): String {
    if (environment == null) return ""
    if (environment.shell == "ssh") {
        return buildString {
            appendLine("- Workspace storage is directly linked to a remote computer folder via SSH/SFTP (`/workspace` maps to the computer directory).")
            appendLine("- Shell commands execute directly on the remote computer.")
        }
    }
    return buildString {
        environment.distro?.let { appendLine(texts.text("prompt.workspace_env_distro", "distro" to it)) }
        arch?.let {
            val packageArch = if (it == "aarch64") "arm64" else "amd64"
            appendLine(texts.text("prompt.workspace_env_arch", "arch" to it, "package_arch" to packageArch))
        }
        appendLine(
            if (environment.shell == "/bin/bash") texts.text("prompt.workspace_env_bash")
            else texts.text("prompt.workspace_env_sh", "shell" to environment.shell),
        )
    }
}

fun workspaceReminderPrompt(
    workspaceName: String,
    exposedTargets: Set<String>,
    cwd: String?,
    overrides: Map<String, ToolOverride>,
    capabilities: WorkspaceRequestCapabilities?,
    rootfsEnvironment: String = capabilities?.rootfsEnvironment.orEmpty(),
    remoteEnabled: Boolean = capabilities?.remoteEnabled == true,
    remotePath: String? = capabilities?.remotePath,
    hideRemotePath: Boolean = false,
    texts: PromptTexts = PromptTexts.ORIGINAL_EN,
    shellReady: Boolean = capabilities?.shellReady ?: true,
    backendKind: WorkspaceBackendKind = capabilities?.backendKind
        ?: if (remoteEnabled) WorkspaceBackendKind.SSH_DIRECT else WorkspaceBackendKind.LOCAL,
    sandboxWorkspaceDir: String? = capabilities?.sandboxWorkspaceDir,
    sandboxEffectivePublicHost: String? = capabilities?.sandboxEffectivePublicHost,
    sandboxPublicAccessEnabled: Boolean = capabilities?.sandboxPublicAccessEnabled ?: !sandboxEffectivePublicHost.isNullOrBlank(),
    sandboxIdleMinutes: Int? = capabilities?.sandboxIdleMinutes,
    sandboxAutoPause: Boolean = capabilities?.sandboxAutoPause ?: true,
): String {
    val isSandbox = backendKind == WorkspaceBackendKind.SANDBOX
    val isSsh = backendKind == WorkspaceBackendKind.SSH_DIRECT
    val isNonLocal = backendKind != WorkspaceBackendKind.LOCAL
    val effectiveShellReady = if (isNonLocal) true else (capabilities?.shellReady ?: shellReady)
    val spec = BuiltinToolCatalog.require(
        BuiltinToolIds.WORKSPACE_REMINDER,
    )
    val remoteContext = if (isSsh) {
        buildRemotePromptContext(
            rawRemotePath = remotePath,
            filesScope = capabilities?.filesScope,
            hidePath = hideRemotePath,
        )
    } else {
        null
    }
    val codemodeBlock = capabilities?.codemodeCatalogBlock
        ?.takeIf { capabilities.codemodeMode != me.rerere.rikkihub.data.db.entity.CodemodeMode.OFF && it.isNotBlank() }
    val rawExtraMounts = if (capabilities == null) {
        workspaceMountPromptLines(exposedTargets, canReadFiles = true, remoteEnabled = isNonLocal, texts = texts)
    } else {
        capabilities.filesScope?.let { workspaceScopePromptLine(it, isNonLocal, texts) }.orEmpty() +
            workspaceMountPromptLines(
                exposedTargets = capabilities.exposedTargets,
                canReadFiles = capabilities.hasReadbackTool,
                capabilities = capabilities,
                remoteEnabled = isNonLocal,
                texts = texts,
            )
    }
    if (isSandbox) {
        val customTemplate = overrides[spec.id]?.systemPrompt?.takeIf { it.isNotBlank() }
        val sandboxEnv = sandboxEnvironmentPromptLines(
            workspaceDir = sandboxWorkspaceDir,
            effectivePublicHost = sandboxEffectivePublicHost,
            idleMinutes = sandboxIdleMinutes,
            autoPause = sandboxAutoPause,
            publicAccessEnabled = sandboxPublicAccessEnabled,
        )
        val toolsBlock = availableWorkspaceToolsBlock(capabilities, remoteContextOverride = null, shellReadyOverride = true, texts = texts)
        if (customTemplate != null) {
            val templateHasExtraMounts = "{{extra_mounts}}" in customTemplate
            val extraMounts = if (codemodeBlock != null && templateHasExtraMounts) {
                codemodeBlock.trimEnd() + "\n" + rawExtraMounts
            } else {
                rawExtraMounts
            }
            val placeholders = builtinToolPlaceholders(
                cwd = cwd,
                workspaceName = workspaceName,
                extraMounts = extraMounts,
                shellReady = true,
                texts = texts,
            ) + mapOf(
                WORKSPACE_TOOLS_PLACEHOLDER to toolsBlock,
                ROOTFS_ENVIRONMENT_PLACEHOLDER to sandboxEnv,
            )
            val rendered = interpolateToolText(text = customTemplate, placeholders = placeholders).trim()
            if (codemodeBlock != null && !templateHasExtraMounts) {
                val endTag = "</workspace>"
                return if (rendered.endsWith(endTag)) {
                    rendered.removeSuffix(endTag).trimEnd() + "\n" + codemodeBlock.trim() + "\n" + endTag
                } else {
                    rendered + "\n" + codemodeBlock.trim()
                }
            }
            return rendered
        }
        return buildString {
            appendLine("<workspace>")
            appendLine("You have access to a cloud sandbox workspace named \"$workspaceName\".")
            append(sandboxEnv)
            if (toolsBlock.isNotBlank()) appendLine(toolsBlock)
            if (codemodeBlock != null) appendLine(codemodeBlock.trim())
            if (rawExtraMounts.isNotBlank()) append(rawExtraMounts)
            val cwdLine = builtinToolPlaceholders(cwd = cwd, workspaceName = workspaceName, shellReady = true, texts = texts)["cwd_line"].orEmpty()
            if (cwdLine.isNotBlank()) append(cwdLine)
            append("</workspace>")
        }.trim()
    }
    val templateKey = when {
        isSsh -> "prompt.workspace_reminder_remote"
        !effectiveShellReady -> "prompt.workspace_reminder_light"
        else -> "tool.${spec.id}.system_prompt"
    }
    val customTemplate = overrides[spec.id]?.systemPrompt?.takeIf { it.isNotBlank() }
    val effectiveEnvironment = when {
        remoteContext != null -> remoteEnvironmentPromptLines(remoteContext, texts)
        !effectiveShellReady -> ""
        else -> rootfsEnvironment
    }
    val templateHasExtraMounts = "{{extra_mounts}}" in (customTemplate ?: texts.raw(templateKey).orEmpty())
    val extraMounts = if (codemodeBlock != null && templateHasExtraMounts) {
        codemodeBlock.trimEnd() + "\n" + rawExtraMounts
    } else {
        rawExtraMounts
    }
    val placeholders = builtinToolPlaceholders(
        cwd = cwd,
        workspaceName = workspaceName,
        extraMounts = extraMounts,
        shellReady = effectiveShellReady,
        texts = texts,
    ) + mapOf(
        WORKSPACE_TOOLS_PLACEHOLDER to
            availableWorkspaceToolsBlock(capabilities, remoteContext, effectiveShellReady, texts),
        ROOTFS_ENVIRONMENT_PLACEHOLDER to effectiveEnvironment,
    )
    val rendered = if (customTemplate == null) {
        texts.text(templateKey, placeholders).trim()
    } else {
        interpolateToolText(text = customTemplate, placeholders = placeholders).trim()
    }
    if (codemodeBlock != null && !templateHasExtraMounts) {
        val endTag = "</workspace>"
        return if (rendered.endsWith(endTag)) {
            rendered.removeSuffix(endTag).trimEnd() + "\n" + codemodeBlock.trim() + "\n" + endTag
        } else {
            rendered + "\n" + codemodeBlock.trim()
        }
    }
    return rendered
}

/**
 * 多工作区总览提示词：单区绝不调用本函数（继续走旧 [workspaceReminderPrompt]）。
 * 逐区列出真实类型、精确路由标识 `${name}#${idPrefix}`、目录/范围、可用工具及不可用原因，
 * 明确指引调用文件/发现/命令工具时必须传入精确的 `workspace` 参数；主区保留原 cwd/filesScope/mounts，
 * 附加区从自身根开始，不借主区 `/device`、`/tool_outputs`、`/subagent_runs` 或密钥。
 */
fun multiWorkspaceReminderPrompt(
    primary: WorkspaceRequestCapabilities,
    boundWorkspaces: List<BoundWorkspacePromptInfo>,
    overrides: Map<String, ToolOverride>,
    texts: PromptTexts = PromptTexts.ORIGINAL_EN,
): String {
    if (boundWorkspaces.size < 2) {
        return workspaceReminderPrompt(
            workspaceName = primary.workspaceName,
            exposedTargets = primary.exposedTargets,
            cwd = primary.instructionsCwd,
            overrides = overrides,
            capabilities = primary,
            texts = texts,
        )
    }
    return buildString {
        appendLine("<workspaces>")
        appendLine("Multiple workspaces are bound to this conversation (${boundWorkspaces.size} total).")
        appendLine("Every workspace tool call MUST include the required `workspace` parameter set to the exact identifier shown below (do not strip or alter the `#...` suffix).")
        appendLine()
        for (ws in boundWorkspaces) {
            val roleTag = if (ws.isPrimary) "primary" else "extra"
            val kindTag = when {
                ws.isSandbox -> "cloud sandbox"
                ws.isSsh -> "SSH remote"
                ws.freehandMode -> "local (Freehand command-only)"
                !ws.shellReady -> "local (files only, no Linux shell)"
                else -> "local"
            }
            appendLine("## `${ws.label}` ($roleTag · $kindTag)")
            if (ws.unavailableReason != null) {
                appendLine("- Status: unavailable (${ws.unavailableReason}). Do not target this workspace until it is ready.")
            } else {
                if (ws.isPrimary) {
                    if (ws.filesScope != null) {
                        append(workspaceScopePromptLine(ws.filesScope, ws.remoteEnabled, texts))
                    } else if (!ws.cwd.isNullOrBlank()) {
                        appendLine("- Working directory: `${ws.cwd}`")
                    }
                } else {
                    appendLine("- Root: starts from this workspace's own root (does not inherit primary workspace cwd, `/device`, `/tool_outputs`, or `/subagent_runs`).")
                }
                when {
                    ws.isSandbox -> append(
                        sandboxEnvironmentPromptLines(
                            workspaceDir = ws.sandboxWorkspaceDir,
                            effectivePublicHost = ws.sandboxEffectivePublicHost,
                            idleMinutes = ws.sandboxIdleMinutes,
                            autoPause = ws.sandboxAutoPause,
                            publicAccessEnabled = ws.sandboxPublicAccessEnabled,
                        ),
                    )
                    ws.isSsh -> {
                        val rc = buildRemotePromptContext(ws.remotePath, ws.filesScope)
                        append(remoteEnvironmentPromptLines(rc, texts))
                    }
                    ws.rootfsEnvironment.isNotBlank() -> append(ws.rootfsEnvironment)
                }
                if (ws.freehandMode && !ws.isPrimary) {
                    appendLine("- Mode: Freehand (command execution only via shell tool; file tools are not enabled for this workspace).")
                }
                if (ws.exposedTargets.isNotEmpty()) {
                    append(
                        workspaceMountPromptLines(
                            exposedTargets = ws.exposedTargets,
                            canReadFiles = ws.availableToolNames.keys.any {
                                it in WorkspaceRequestCapabilities.READBACK_TOOL_IDS
                            } || (ws.codemodeMode == me.rerere.rikkihub.data.db.entity.CodemodeMode.ONLY &&
                                ws.codemodeCallableTools.keys.any { it in WorkspaceRequestCapabilities.READBACK_TOOL_IDS }),
                            capabilities = if (ws.isPrimary) primary else null,
                            remoteEnabled = ws.remoteEnabled,
                            texts = texts,
                        ),
                    )
                }
                val directTools = ws.availableToolNames.values.distinct().sorted()
                val codemodeTools = ws.codemodeCallableTools.values.distinct().sorted()
                when {
                    directTools.isNotEmpty() -> {
                        appendLine("- Available tools: ${directTools.joinToString(", ") { "`$it`" }}")
                        if (codemodeTools.isNotEmpty()) {
                            appendLine("- Available via codemode: ${codemodeTools.joinToString(", ") { "`tools.$it`" }}")
                        }
                    }
                    ws.codemodeMode == me.rerere.rikkihub.data.db.entity.CodemodeMode.ONLY && codemodeTools.isNotEmpty() ->
                        appendLine("- Available via codemode only: ${codemodeTools.joinToString(", ") { "`tools.$it`" }}")
                    codemodeTools.isNotEmpty() ->
                        appendLine("- Available via codemode: ${codemodeTools.joinToString(", ") { "`tools.$it`" }}")
                    else ->
                        appendLine("- Available tools: none (all tools disabled or backend not ready).")
                }
            }
            appendLine()
        }
        val codemodeBlock = primary.codemodeCatalogBlock
            .takeIf { primary.codemodeMode != me.rerere.rikkihub.data.db.entity.CodemodeMode.OFF && it.isNotBlank() }
        if (codemodeBlock != null) {
            appendLine(codemodeBlock.trim())
        }
        append("</workspaces>")
    }.trim()
}


// ---------------------------------------------------------------------------
// 工具输出截断策略（提示侧；GenerationLoop.maybeTruncateToolOutput 接入）
// ---------------------------------------------------------------------------

private const val UPSTREAM_CAPTURE_TRUNCATION_KEY = "upstreamCaptureTruncation"

data class UpstreamCaptureTruncation(
    val limitCharsPerStream: Int,
    val stdoutTruncated: Boolean,
    val stderrTruncated: Boolean,
) {
    fun toMetadata(): JsonObject = buildJsonObject {
        put(UPSTREAM_CAPTURE_TRUNCATION_KEY, buildJsonObject {
            put("limitCharsPerStream", limitCharsPerStream)
            put("stdoutTruncated", stdoutTruncated)
            put("stderrTruncated", stderrTruncated)
        })
    }
}

internal fun UIMessagePart.Text.upstreamCaptureTruncation(): UpstreamCaptureTruncation? {
    val value = metadata?.get(UPSTREAM_CAPTURE_TRUNCATION_KEY) as? JsonObject ?: return null
    val limit = (value["limitCharsPerStream"] as? JsonPrimitive)?.intOrNull ?: return null
    val stdout = (value["stdoutTruncated"] as? JsonPrimitive)?.booleanOrNull ?: return null
    val stderr = (value["stderrTruncated"] as? JsonPrimitive)?.booleanOrNull ?: return null
    return UpstreamCaptureTruncation(limit, stdout, stderr)
}

/**
 * 截断决策：
 * - 返回 null = 不超阈值，原样返回 output；
 * - [persistFullOutput]=true = 把已采集的结果写入 `/tool_outputs/<file>` 并给回读指引
 *   （仅当确有可用回读工具且 `/tool_outputs` 已挂载）；
 * - 否则明确截断：不保存全文、不宣称可回读。
 */
data class ToolOutputTruncationPlan(
    val totalChars: Int,
    val persistFullOutput: Boolean,
    /** 提示中展示的回读工具 wire 名（persistFullOutput=false 时为 null）。 */
    val readbackWireName: String?,
    /** 回读工具的 stableId（决定指引措辞：shell 族 vs 读文件族）。 */
    val readbackStableId: String?,
    val upstreamCaptureTruncation: UpstreamCaptureTruncation? = null,
    val remoteEnabled: Boolean = false,
)

/**
 * 计算截断计划。
 * - `capabilities != null` → 只信 [WorkspaceRequestCapabilities.canSaveToolOutputs]。
 * - `capabilities == null` → 用 [fallbackCanSave]（GenerationLoop 旧 hasShellAccess 判断），
 *   保持固定 tools 调用者的旧行为（有 shell 即落盘并给 shell 指引）。
 */
/**
 * Built-in tools whose output is never truncated: the search result list and citation links need
 * the complete JSON, and its size is already bounded by the configured result count.
 */
private val UNTRUNCATED_BUILTIN_TOOLS = setOf(
    BuiltinToolIds.SEARCH_WEB,
    BuiltinToolIds.CODEMODE,
)

/** [toolName] is the wire name of the call; a ToolOverride or provider rename may have renamed the built-in tool. */
fun isToolOutputTruncationExempt(
    toolName: String,
    overrides: Map<String, ToolOverride>,
    stableId: String? = null,
): Boolean =
    (stableId != null && stableId in UNTRUNCATED_BUILTIN_TOOLS) ||
        resolveBuiltinToolId(toolName, overrides) in UNTRUNCATED_BUILTIN_TOOLS

fun planToolOutputTruncation(
    totalChars: Int,
    maxOutputChars: Int,
    capabilities: WorkspaceRequestCapabilities?,
    fallbackCanSave: Boolean,
    upstreamCaptureTruncation: UpstreamCaptureTruncation? = null,
): ToolOutputTruncationPlan? {
    if (totalChars <= maxOutputChars) return null
    val canSave = capabilities?.canSaveToolOutputs ?: fallbackCanSave
    return ToolOutputTruncationPlan(
        totalChars = totalChars,
        persistFullOutput = canSave,
        readbackWireName = if (canSave) capabilities?.readbackWireName ?: BuiltinToolIds.WORKSPACE_SHELL else null,
        readbackStableId = if (canSave) capabilities?.readbackStableId ?: BuiltinToolIds.WORKSPACE_SHELL else null,
        upstreamCaptureTruncation = upstreamCaptureTruncation,
        remoteEnabled = capabilities?.remoteEnabled == true,
    )
}

private fun toolOutputReadbackGuidance(stableId: String?, wireName: String, path: String): String {
    if (wireName.startsWith("tools.")) {
        return when (stableId) {
            BuiltinToolIds.WORKSPACE_SHELL, BuiltinToolIds.BASH ->
                "Use `codemode` with `$wireName` to read in chunks (e.g. `head -n 200 \"$path\"` or `grep -n \"pattern\" \"$path\"`)."
            BuiltinToolIds.WORKSPACE_READ_FILE ->
                "Use `codemode` with `$wireName({ path: \"$path\", offset: 0 })` and follow `nextOffset`."
            else -> "Use `codemode` with `$wireName` to read `$path`."
        }
    }
    return when (stableId) {
        BuiltinToolIds.WORKSPACE_SHELL, BuiltinToolIds.BASH -> {
            val tool = if (wireName == BuiltinToolIds.BASH) "the bash tool" else "`$wireName`"
            "Use $tool to read in chunks with `head -n 200 \"$path\"` or `sed -n '1,200p' \"$path\"`, " +
                "or find matches with `grep -n \"pattern\" \"$path\"`."
        }
        BuiltinToolIds.WORKSPACE_READ_FILE ->
            "Use `$wireName` with `path=\"$path\"` and `offset=0`, then pass each returned `nextOffset` as `offset`."
        else -> "Use `$wireName` to read `$path`."
    }
}

/**
 * 渲染截断提示正文（preview 之后的头部分）。
 * [fileName] 仅在 persistFullOutput 时提供（已落盘的文件名，不含目录）。
 */
fun ToolOutputTruncationPlan.renderNotice(
    fileName: String?,
    preview: String,
    persistError: String? = null,
): String = buildString {
    val capture = upstreamCaptureTruncation
    if (capture == null) {
        appendLine("[Tool output truncated: $totalChars characters total]")
    } else {
        val streams = listOfNotNull(
            "stdout".takeIf { capture.stdoutTruncated },
            "stderr".takeIf { capture.stderrTruncated },
        ).joinToString(", ")
        appendLine("[Tool output truncated: $totalChars encoded characters captured; upstream command output exceeded the ${capture.limitCharsPerStream}-character per-stream capture limit ($streams) and later output was discarded]")
    }
    if (persistFullOutput && fileName != null) {
        val dir = WorkspaceRequestCapabilities.TOOL_OUTPUTS_GUEST_PATH
        if (capture == null) {
            appendLine("Full output saved to: $dir/$fileName")
        } else {
            appendLine("Captured prefix only saved to: $dir/$fileName (output beyond the per-stream capture limit was NOT captured and is NOT in this file; redirect output to a file or narrow it with tail/grep to inspect later output).")
        }
        appendLine(toolOutputReadbackGuidance(readbackStableId, readbackWireName ?: "the file read tool", "$dir/$fileName"))
    } else if (persistFullOutput && persistError != null) {
        if (capture == null) {
            appendLine(
                "The tool call completed and returned output, but saving the full output to /tool_outputs failed ($persistError). " +
                    "Only the preview below is shown. Check the preview for the tool's actual status; " +
                    "do not blindly re-run actions with side effects solely because saving the full output failed. " +
                    "For future calls, consider narrowing output if needed."
            )
        } else {
            appendLine(
                "The tool call completed and returned output, but saving the captured prefix to /tool_outputs failed ($persistError). " +
                    "Output beyond the per-stream capture limit was already discarded, and only the preview below is shown. " +
                    "Check the preview for the tool's actual status; do not blindly re-run actions with side effects. " +
                    "For future calls, redirect output to a file or narrow it with tail/grep if needed."
            )
        }
    } else if (capture != null) {
        appendLine("The captured prefix was not saved. Output beyond the per-stream capture limit was discarded. Redirect output to a file or narrow it with tail/grep to inspect later output.")
    } else if (persistFullOutput) {
        appendLine("The full output was not saved.")
    } else if (remoteEnabled) {
        appendLine("The full output was not saved: remote shell commands cannot access `/tool_outputs` and no local file-reading tool is enabled (or `/tool_outputs` is not mounted).")
    } else {
        appendLine("The full output was not saved: no shell/read tool is enabled or `/tool_outputs` is not mounted for this workspace.")
    }
    appendLine()
    append(preview)
}
