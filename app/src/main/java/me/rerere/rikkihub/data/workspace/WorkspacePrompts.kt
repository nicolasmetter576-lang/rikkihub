package me.rerere.rikkihub.data.workspace

import me.rerere.common.prompt.PromptTexts
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.tools.BookPromptLanguage
import me.rerere.rikkihub.data.ai.tools.BookToolPrompts
import me.rerere.rikkihub.data.ai.tools.BuiltinToolCatalog
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.ai.tools.builtinToolPlaceholders
import me.rerere.rikkihub.data.ai.tools.extraMountPromptLines
import me.rerere.rikkihub.data.ai.tools.interpolateToolText
import me.rerere.rikkihub.data.ai.tools.resolveBuiltinToolId

/**
 * 工作区提示/输出截断的纯函数辅助（无 Android 依赖，可 JVM 单测）。
 * 「真实能力」一律来自 [WorkspaceRequestCapabilities]；capabilities == null 的分支
 * 逐字复刻旧固定文案，供固定 tools 的旧调用方保持兼容。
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
    isBookMode: Boolean = false,
): String = buildString {
    if (context.safeDisplayPath != null) {
        appendLine("- Connected remote directory: `${context.safeDisplayPath}`.")
    }
    when (context.pathStyle) {
        RemotePathStyle.WINDOWS -> appendLine(
            "- Remote path style is Windows; the remote shell may be `cmd.exe`, PowerShell, or a POSIX shell, so avoid assuming Linux/bash-only syntax.",
        )
        RemotePathStyle.POSIX -> appendLine(
            "- Remote path style is POSIX; shell commands execute directly on the remote computer.",
        )
        RemotePathStyle.UNKNOWN -> appendLine(
            "- Shell commands execute directly on the remote computer; do not assume a specific OS or bash-only syntax.",
        )
    }
    if (isBookMode) {
        appendLine("- Remote book files are read through a phone-local mirror cache (with best-effort pull sync), and file-tool writes sync through to the remote computer.")
    }
}

private val REMOTE_WORKSPACE_REMINDER_TEMPLATE = """
    <workspace>
    You have access to a remote computer workspace named "{{workspace_name}}", connected directly over SSH/SFTP (direct access to the remote computer's files and shell, not an isolated local container).
    - File tools use the virtual prefix `/workspace` to read and write files directly in the connected remote directory (for example `/workspace/notes.md`). Changes immediately modify files on the remote computer.
    - RikkaHub does not create a `/workspace` mount on the remote computer; shell commands start in the connected remote directory and should use relative paths (or the real remote directory path if provided below).
    {{rootfs_environment}}{{available_tools}}
    {{extra_mounts}}{{cwd_line}}</workspace>
""".trimIndent()

private val REMOTE_HARNESS_MINIMAL_REMINDER_TEMPLATE = """
    <workspace>
    You have access to a remote computer workspace named "{{workspace_name}}", connected directly over SSH/SFTP (direct access to the remote computer's files and shell, not an isolated local container).
    - File tools use the virtual prefix `/workspace` to view, create, and edit files directly in the connected remote directory (for example `/workspace/notes.md`). Changes immediately modify files on the remote computer.
    - RikkaHub does not create a `/workspace` mount on the remote computer; shell commands start in the connected remote directory and should use relative paths (or the real remote directory path if provided below).
    - This workspace uses the DeepSeek Harness minimal tool surface. Only call the tools declared for this request.
    {{rootfs_environment}}{{available_tools}}
    {{extra_mounts}}{{cwd_line}}</workspace>
""".trimIndent()

private val LIGHT_WORKSPACE_REMINDER_TEMPLATE = """
    <workspace>
    You have access to a persistent workspace named "{{workspace_name}}".
    - The workspace files area is mounted at `/workspace`. Use it as your working directory; files written there persist across turns of this conversation.
    - All paths passed to workspace tools must be absolute under `/workspace` or the mounted directories below (for example `/workspace/notes.md`).
    - No Linux environment is installed for this workspace, so shell commands are unavailable.
    {{available_tools}}
    {{extra_mounts}}{{cwd_line}}</workspace>
""".trimIndent()

private val LIGHT_HARNESS_MINIMAL_REMINDER_TEMPLATE = """
    <workspace>
    You have access to a persistent workspace named "{{workspace_name}}".
    - The workspace files area is mounted at `/workspace`. Use it as your working directory; files written there persist across turns of this conversation.
    - This workspace uses the DeepSeek Harness minimal tool surface. Do not call `workspace_read_file`, `workspace_write_file`, `workspace_edit_file`, or `workspace_shell`.
    - No Linux environment is installed for this workspace, so shell commands are unavailable.
    {{available_tools}}
    {{extra_mounts}}{{cwd_line}}</workspace>
""".trimIndent()

internal fun remoteWorkspaceToolDescription(
    stableId: String,
    promptLanguage: BookPromptLanguage?,
    context: RemotePromptContext,
    isBookMode: Boolean,
): String? {
    val realPathNoteEn = if (context.allowRealAbsolutePathInFileTools) {
        " You may also pass a real absolute path inside the connected remote directory."
    } else {
        ""
    }
    val realPathNoteZh = if (context.allowRealAbsolutePathInFileTools) {
        "也可以传已连接电脑目录内的真实绝对路径。"
    } else {
        ""
    }
    val syncWriteNoteEn = if (isBookMode) " Changes write through to the remote computer's original manuscript files." else " Changes modify the remote computer's files directly over SSH/SFTP."
    val syncReadNoteEn = if (isBookMode) " Reads come from the phone-local mirror cache synced with the remote computer over SSH/SFTP." else " Files are read directly from the connected remote computer over SSH/SFTP."
    val shellHintEn = when (context.pathStyle) {
        RemotePathStyle.WINDOWS -> " Remote paths use Windows style; the remote shell may be cmd.exe, PowerShell, or a POSIX shell."
        RemotePathStyle.POSIX -> ""
        RemotePathStyle.UNKNOWN -> " Do not assume a specific remote OS or bash-only syntax."
    }
    val shellHintZh = when (context.pathStyle) {
        RemotePathStyle.WINDOWS -> "远端为 Windows 路径格式，远端 shell 可能是 cmd.exe、PowerShell 或 POSIX shell，避免假设 Linux/bash 专属语法。"
        RemotePathStyle.POSIX -> ""
        RemotePathStyle.UNKNOWN -> "不要假定特定操作系统或 bash 专属语法。"
    }

    if (promptLanguage == BookPromptLanguage.ZH) {
        return when (stableId) {
            BuiltinToolIds.WORKSPACE_READ_FILE ->
                "读一个远程作品文件：设定、大纲、笔记、正文都可以，也能看图片（png、jpg、jpeg、gif、webp、bmp、svg、heic、heif、avif、ico）。文本须是 UTF-8。\n" +
                    "书稿通过 SSH/SFTP 与电脑目录同步，读取走手机本地镜像缓存。路径使用虚拟前缀 /workspace（如 /workspace/第1章.md）；${realPathNoteZh}读章节正文用按章读的工具更方便。\n" +
                    "文本可用 offset（从 0 起算的 UTF-16 偏移量）和 max_chars 分段读取。把返回的 nextOffset 作为下一页的 offset。跨页无损拼接要求文件在读取期间保持不变。读图片时省略这两个参数。"
            BuiltinToolIds.WORKSPACE_WRITE_FILE ->
                "写一个 UTF-8 文本文件，用于新建章节、设定、大纲，或整篇重写，改动会写穿同步回电脑原文件。路径使用虚拟前缀 /workspace；$realPathNoteZh\n" +
                    "只改几处时用编辑工具，不要整篇重写，免得动到作者没让改的地方。\n" +
                    "text 里只放文件内容本身。新建的章节写完后还要编入目录。"
            BuiltinToolIds.WORKSPACE_EDIT_FILE ->
                "修改一个 UTF-8 文本文件里的文字，修稿优先用它，改动会写穿同步回电脑原文件。路径使用虚拟前缀 /workspace；$realPathNoteZh\n" +
                    "old_text 照抄原文（含标点、全角空格和换行），默认要求在文件里只出现一次，不唯一就多带几个字；replace_all=true 时全部替换。\n" +
                    "找不到完全一致的原文时，会自动尝试忽略空白差异的整行匹配。\n" +
                    "只替换需要改的句子，前后文不要带进来重写。"
            BuiltinToolIds.WORKSPACE_SHELL ->
                "直接在已连接的远端电脑书稿目录运行命令（SSH），不创建 `/workspace` 挂载；cwd 是相对电脑书稿根目录的路径。{{cwd_clause}}$shellHintZh\n" +
                    "适合批量处理、统计、格式转换；改正文用编辑工具，不要用批处理整篇替换，除非用户明确要求。"
            BuiltinToolIds.SUBAGENT ->
                "派一个子代理在当前远程作品工作区完成边界清楚的活，例如通读几章找前后矛盾、整理人物设定、核对时间线。它用当前工作区的工具（不含本工具），最后交回简短报告和改动过的文件。\n" +
                    "prompt 写任务本身，要自成一体；description 是卡片标题（可选）；工作区允许时可用 context 附上它需要看到的片段。\n" +
                    "正文由你自己写，不要让子代理改正文，除非用户这样要求。一步就能查到的事不要派它。"
            else -> null
        }
    }

    if (promptLanguage == BookPromptLanguage.EN) {
        return when (stableId) {
            BuiltinToolIds.WORKSPACE_READ_FILE ->
                "Read a remote manuscript file: setting notes, outlines, drafts, prose, or an image (png, jpg, jpeg, gif, webp, bmp, svg, heic, heif, avif, ico). Text must be UTF-8.$syncReadNoteEn\n" +
                    "Use virtual paths under /workspace (for example /workspace/Chapter 1.md).$realPathNoteEn For the prose of a chapter, reading by chapter number is easier.\n" +
                    "To page through text, use offset (zero-based UTF-16) and optionally max_chars. Pass each returned nextOffset as offset.\n" +
                    "Pages reconstruct the file exactly if it remains unchanged between reads. Omit both parameters for images."
            BuiltinToolIds.WORKSPACE_WRITE_FILE ->
                "Write a UTF-8 text file: a new chapter, setting notes, an outline, or a complete rewrite.$syncWriteNoteEn Use virtual paths under /workspace.$realPathNoteEn\n" +
                    "To change a few passages use the edit tool instead of rewriting the file, so nothing the author did not ask about is altered.\n" +
                    "text holds only the content of the file. After creating a chapter, add it to the contents."
            BuiltinToolIds.WORKSPACE_EDIT_FILE ->
                "Change passages of a UTF-8 text file; preferred for revising.$syncWriteNoteEn Use virtual paths under /workspace.$realPathNoteEn\n" +
                    "Copy old_text exactly from the file (punctuation, full-width spaces and line breaks included). It must occur exactly once unless replace_all=true; include a few more words if it is not unique.\n" +
                    "If no exact match is found, whitespace-tolerant line matching is attempted automatically.\n" +
                    "Replace only the sentences that need to change; do not pull the surrounding text in and rewrite it."
            BuiltinToolIds.WORKSPACE_SHELL ->
                "Run a command directly on the connected remote computer over SSH, starting in the remote manuscript directory (no `/workspace` mount is created on the remote computer). cwd is relative to the remote manuscript root.{{cwd_clause}}$shellHintEn\n" +
                    "Good for batch processing, statistics and conversion. Change prose with the edit tool, not bulk command replacement, unless the user explicitly asks."
            BuiltinToolIds.SUBAGENT ->
                "Hand a bounded job on this remote book workspace to a nested worker, such as reading several chapters for contradictions, collecting character facts or checking the timeline. It uses the current workspace tools (except this one) and returns a short report plus the files it changed.\n" +
                    "Put a self-contained task in prompt; description is an optional card title; if the workspace allows it, context can carry excerpts the worker should see.\n" +
                    "Write the prose yourself; do not let the worker change prose unless the user asks for that. Do not use it for something one lookup answers."
            else -> null
        }
    }

    return when (stableId) {
        BuiltinToolIds.WORKSPACE_READ_FILE ->
            "Read a file from the connected remote computer workspace over SSH/SFTP (or exposed phone-local /tool_outputs and /subagent_runs). Use the virtual prefix /workspace for files in the connected remote directory (for example /workspace/notes.md).$realPathNoteEn Supports UTF-8 text files and image files (png, jpg, jpeg, gif, webp, bmp, svg, heic, heif, avif, ico). To page through text, use offset (zero-based UTF-16) and optionally max_chars. Pass each returned nextOffset as offset. Pages reconstruct the file exactly if it remains unchanged between reads. Omit both parameters for images."
        BuiltinToolIds.WORKSPACE_WRITE_FILE ->
            "Write a UTF-8 text file directly on the connected remote computer over SSH/SFTP. Use the virtual prefix /workspace for files in the connected remote directory (for example /workspace/notes.md).$realPathNoteEn"
        BuiltinToolIds.WORKSPACE_EDIT_FILE ->
            "Edit a UTF-8 text file directly on the connected remote computer over SSH/SFTP. Use the virtual prefix /workspace for files in the connected remote directory (for example /workspace/notes.md).$realPathNoteEn Provide old_text and new_text. By default old_text must occur exactly once; set replace_all=true to replace every occurrence. If no exact match is found, whitespace-tolerant line matching is attempted automatically."
        BuiltinToolIds.WORKSPACE_SHELL ->
            "Run a shell command directly on the connected remote computer over SSH. RikkaHub does not create a `/workspace` mount on the remote computer; use relative paths in commands. Use cwd for a path relative to the connected remote directory.{{cwd_clause}}$shellHintEn"
        BuiltinToolIds.BASH -> buildString {
            appendLine("Run shell commands directly on the connected remote computer over SSH.")
            appendLine("* When invoking this tool, the contents of the \"command\" parameter does NOT need to be XML-escaped.")
            appendLine("* Commands start in the scoped directory or connected remote directory; RikkaHub does not create a `/workspace` mount on the remote computer, so prefer relative paths.")
            appendLine("* Persistent working directory and environment across calls apply only when the remote computer runs a POSIX shell; recognized non-POSIX Windows shells (`cmd.exe` / PowerShell) execute each call statelessly and reset working directory and environment.")
            if (context.pathStyle == RemotePathStyle.WINDOWS) {
                appendLine("* Remote path style is Windows; the remote shell may be `cmd.exe`, PowerShell, or a POSIX shell, so avoid assuming Linux/bash-only syntax.")
            } else if (context.pathStyle == RemotePathStyle.UNKNOWN) {
                appendLine("* Do not assume a specific remote OS or bash-only syntax.")
            }
            appendLine("* Commands execute directly under the remote SSH account (not an offline local container). Network and tools depend on the remote computer.")
            appendLine("* Please avoid commands that may produce a very large amount of output.")
        }.trimEnd()
        BuiltinToolIds.STR_REPLACE_EDITOR -> buildString {
            appendLine("Custom editing tool for viewing, creating and editing files on the connected remote computer over SSH/SFTP (and viewing exposed phone-local `/tool_outputs` or `/subagent_runs`).")
            appendLine("* Use the virtual prefix `/workspace` for remote workspace files (for example `/workspace/notes.md`).$realPathNoteEn")
            appendLine("* Changes modify files directly on the remote computer and persist across turns.")
            appendLine("* If `path` is a file, `view` displays numbered lines. If `path` is a directory, `view` lists non-hidden files and directories up to 2 levels deep.")
            appendLine("* The `create` command cannot be used if the specified `path` already exists as a file.")
            appendLine("* If a `command` generates a long output, it will be truncated and marked with `<response clipped>`.")
            appendLine()
            appendLine("Notes for using the `str_replace` command:")
            appendLine("* The `old_str` parameter should match EXACTLY one or more consecutive lines from the original file. Be mindful of whitespaces!")
            appendLine("* If the `old_str` parameter is not unique in the file, the replacement will not be performed. Make sure to include enough context in `old_str` to make it unique")
            appendLine("* The `new_str` parameter should contain the edited lines that should replace the `old_str`")
        }.trimEnd()
        BuiltinToolIds.SUBAGENT ->
            "Dispatch a workspace subagent to complete a focused task on this remote SSH workspace. The subagent runs with the current workspace tools (except `subagent`) and returns a short report plus the files it changed. Use `prompt` for the task. Optionally set `description` as a short card title. If the workspace allows it, you may also pass `context` with extra excerpts the subagent should see. Do not use this for trivial one-step reads; prefer the workspace file or shell tools directly."
        else -> null
    }
}

private fun legacyToolLines(
    harnessMinimal: Boolean,
    remoteContext: RemotePromptContext? = null,
    shellReady: Boolean = true,
): List<String> {
    if (remoteContext != null) {
        val realNote = if (remoteContext.allowRealAbsolutePathInFileTools) " or real paths inside the connected remote directory" else ""
        return if (harnessMinimal) {
            listOf(
                "  - `bash`: run shell commands on the remote computer (persistent state applies only on POSIX shells; recognized non-POSIX Windows shells run statelessly).",
                "  - `str_replace_editor`: view, create, replace, or insert remote files using virtual `/workspace/...` paths$realNote.",
                "  - `subagent`: dispatch a nested workspace worker for a bounded task on this remote workspace. It cannot call `subagent` itself.",
            )
        } else {
            listOf(
                "  - `workspace_read_file`: read remote workspace files (using `/workspace/...`$realNote) or exposed phone-local outputs.",
                "  - `workspace_write_file` / `workspace_edit_file`: create remote files, or make precise edits to existing remote files.",
                "  - `workspace_shell`: run shell commands directly on the remote computer (accepts `cwd` relative to the connected remote directory).",
                "  - `subagent`: dispatch a nested workspace worker for a bounded task on this remote workspace. It cannot call `subagent` itself.",
            )
        }
    }
    if (!shellReady) {
        return if (harnessMinimal) {
            listOf(
                "  - `str_replace_editor`: view, create, replace, or insert files. Paths must be absolute under `/workspace` (for example `/workspace/notes.md`).",
                "  - `subagent`: dispatch a nested workspace worker for a bounded task. It cannot call `subagent` itself.",
            )
        } else {
            listOf(
                "  - `workspace_read_file`: read file contents.",
                "  - `workspace_write_file` / `workspace_edit_file`: create files, or make precise edits to existing files.",
                "  - `subagent`: dispatch a nested workspace worker for a bounded task. It cannot call `subagent` itself.",
            )
        }
    }
    return if (harnessMinimal) {
        listOf(
            "  - `bash`: a persistent bash shell. Current directory and environment persist across calls.",
            "  - `str_replace_editor`: view, create, replace, or insert files. Paths must be absolute inside Rootfs (for example `/workspace/notes.md`).",
            "  - `subagent`: dispatch a nested workspace worker for a bounded task. It cannot call `subagent` itself.",
        )
    } else {
        listOf(
            "  - `workspace_read_file`: read file contents.",
            "  - `workspace_write_file` / `workspace_edit_file`: create files, or make precise edits to existing files.",
            "  - `workspace_shell`: run shell commands (the files area is mounted at /workspace).",
            "  - `subagent`: dispatch a nested workspace worker for a bounded task. It cannot call `subagent` itself.",
        )
    }
}

/** caps 模式下单个已启用工具的提示行，使用 wire 名（Override 后真实发出的名字）。 */
private fun capabilityToolLine(
    stableId: String,
    wireName: String,
    remoteContext: RemotePromptContext? = null,
    shellReady: Boolean = true,
): String {
    if (remoteContext != null) {
        val realNote = if (remoteContext.allowRealAbsolutePathInFileTools) " or real paths inside the connected remote directory" else ""
        return when (stableId) {
            BuiltinToolIds.WORKSPACE_READ_FILE ->
                "  - `$wireName`: read remote workspace files (via `/workspace/...`$realNote) or exposed phone-local `/tool_outputs` / `/subagent_runs`."
            BuiltinToolIds.WORKSPACE_WRITE_FILE ->
                "  - `$wireName`: create or overwrite files directly on the remote computer."
            BuiltinToolIds.WORKSPACE_EDIT_FILE ->
                "  - `$wireName`: make precise edits to existing files directly on the remote computer."
            BuiltinToolIds.WORKSPACE_SHELL ->
                "  - `$wireName`: run shell commands directly on the remote computer (accepts `cwd` relative to the connected remote directory; defaults to the session working directory or remote root)."
            BuiltinToolIds.BASH ->
                "  - `$wireName`: run shell commands on the remote computer (no `cwd` parameter; starts in the scoped directory or connected remote root). Persistent working directory and environment apply only when the remote host runs a POSIX shell; recognized non-POSIX Windows shells (`cmd.exe` / PowerShell) run statelessly and reset working directory and environment on each call."
            BuiltinToolIds.STR_REPLACE_EDITOR ->
                "  - `$wireName`: view, create, replace, or insert remote files using virtual `/workspace/...` paths$realNote."
            BuiltinToolIds.SUBAGENT ->
                "  - `$wireName`: dispatch a nested workspace worker for a bounded task on this remote workspace. It cannot dispatch further subagents."
            BuiltinToolIds.CODEMODE ->
                "  - `$wireName`: run async JavaScript in QuickJS to orchestrate workspace, memory, search, and MCP tools in one step."
            else -> "  - `$wireName`"
        }
    }
    return when (stableId) {
        BuiltinToolIds.WORKSPACE_READ_FILE -> "  - `$wireName`: read file contents."
        BuiltinToolIds.WORKSPACE_WRITE_FILE -> "  - `$wireName`: create files."
        BuiltinToolIds.WORKSPACE_EDIT_FILE -> "  - `$wireName`: make precise edits to existing files."
        BuiltinToolIds.WORKSPACE_SHELL ->
            "  - `$wireName`: run shell commands (the files area is mounted at /workspace)."
        BuiltinToolIds.BASH ->
            "  - `$wireName`: a persistent bash shell. Current directory and environment persist across calls."
        BuiltinToolIds.STR_REPLACE_EDITOR ->
            if (shellReady) {
                "  - `$wireName`: view, create, replace, or insert files. Paths must be absolute inside Rootfs (for example `/workspace/notes.md`)."
            } else {
                "  - `$wireName`: view, create, replace, or insert files. Paths must be absolute under `/workspace` (for example `/workspace/notes.md`)."
            }
        BuiltinToolIds.SUBAGENT ->
            "  - `$wireName`: dispatch a nested workspace worker for a bounded task. It cannot dispatch further subagents."
        BuiltinToolIds.CODEMODE ->
            "  - `$wireName`: run async JavaScript in QuickJS to orchestrate workspace, memory, search, and MCP tools in one step."
        else -> "  - `$wireName`"
    }
}

private fun shellWireName(caps: WorkspaceRequestCapabilities): String? =
    caps.wireNameOf(BuiltinToolIds.BASH) ?: caps.wireNameOf(BuiltinToolIds.WORKSPACE_SHELL)

private fun editorWireName(caps: WorkspaceRequestCapabilities): String? =
    caps.wireNameOf(BuiltinToolIds.WORKSPACE_EDIT_FILE) ?: caps.wireNameOf(BuiltinToolIds.STR_REPLACE_EDITOR)

private fun preferLine(
    harnessMinimal: Boolean,
    shell: String?,
    editor: String?,
    remoteContext: RemotePromptContext? = null,
): String {
    val shellTasks = if (remoteContext != null && remoteContext.pathStyle != RemotePathStyle.POSIX) {
        "remote shell commands"
    } else {
        "standard Unix tools"
    }
    return when {
        shell != null && editor != null ->
            "- Prefer `$shell` for tasks that $shellTasks handle well, and prefer `$editor` " +
                (if (harnessMinimal) "with `str_replace` for targeted edits over rewriting whole files."
                else "for targeted edits over rewriting whole files.")
        shell != null -> "- Prefer `$shell` for tasks that $shellTasks handle well."
        editor != null -> "- Prefer `$editor` for targeted edits over rewriting whole files."
        else -> ""
    }
}

/**
 * 「Available tools」整块（含标题行与 Prefer 行）。
 * - [capabilities] == null：按 [harnessMinimalFallback] 渲染旧固定清单（与旧模板字面一致）。
 * - 非 null：按 [WorkspaceRequestCapabilities.availableToolNames] 的真实 wire 名渲染；
 *   空表（全关）不推荐任何工具，仅输出一行说明。
 */
fun availableWorkspaceToolsBlock(
    capabilities: WorkspaceRequestCapabilities?,
    harnessMinimalFallback: Boolean = false,
): String = availableWorkspaceToolsBlockInternal(capabilities, harnessMinimalFallback, null)

internal fun availableWorkspaceToolsBlockInternal(
    capabilities: WorkspaceRequestCapabilities?,
    harnessMinimalFallback: Boolean = false,
    remoteContextOverride: RemotePromptContext? = null,
    shellReadyOverride: Boolean? = null,
): String {
    val remoteContext = remoteContextOverride ?: if (capabilities?.remoteEnabled == true) {
        buildRemotePromptContext(capabilities.remotePath, capabilities.filesScope)
    } else {
        null
    }
    val effectiveShellReady = shellReadyOverride ?: capabilities?.shellReady ?: true
    if (capabilities == null) {
        val shellTasks = if (remoteContext != null && remoteContext.pathStyle != RemotePathStyle.POSIX) {
            "remote shell commands"
        } else {
            "standard Unix tools"
        }
        return buildString {
            appendLine("- Available tools:")
            legacyToolLines(harnessMinimalFallback, remoteContext, effectiveShellReady).forEach { appendLine(it) }
            if (effectiveShellReady || remoteContext != null) {
                append("- Prefer `" + (if (harnessMinimalFallback) "bash" else "workspace_shell") +
                    "` for tasks that $shellTasks handle well, and prefer `" +
                    (if (harnessMinimalFallback) "str_replace_editor` with `str_replace`" else "workspace_edit_file`") +
                    " for targeted edits over rewriting whole files.")
            } else {
                append("- Prefer `" +
                    (if (harnessMinimalFallback) "str_replace_editor` with `str_replace`" else "workspace_edit_file`") +
                    " for targeted edits over rewriting whole files.")
            }
        }
    }
    val ordered = LinkedHashSet<String>().apply {
        addAll(WorkspaceRequestCapabilities.READBACK_TOOL_IDS)
        add(BuiltinToolIds.WORKSPACE_WRITE_FILE)
        add(BuiltinToolIds.SUBAGENT)
        addAll(capabilities.availableToolNames.keys)
    }
    val lines = ordered.mapNotNull { stableId ->
        capabilities.availableToolNames[stableId]?.let {
            if (stableId == BuiltinToolIds.STR_REPLACE_EDITOR && capabilities.editorViewOnly) {
                "  - `$it`: view files and directories with `command=view`."
            } else {
                capabilityToolLine(stableId, it, remoteContext, effectiveShellReady)
            }
        }
    }
    val codemodeWire = capabilities.codemodeWireName
    return buildString {
        if (lines.isEmpty() && codemodeWire == null) {
            append("- Workspace tools are currently unavailable for this workspace.")
        } else {
            appendLine("- Available tools:")
            lines.forEach { appendLine(it) }
            if (codemodeWire != null && BuiltinToolIds.CODEMODE !in capabilities.availableToolNames) {
                appendLine("  - `$codemodeWire`: run async JavaScript in QuickJS to orchestrate workspace, memory, search, and MCP tools in one step.")
            }
            val prefer = preferLine(
                harnessMinimal = capabilities.harnessMinimal,
                shell = shellWireName(capabilities),
                editor = if (capabilities.editorViewOnly) null else editorWireName(capabilities),
                remoteContext = remoteContext,
            )
            if (prefer.isNotBlank()) append(prefer)
        }
    }.trimEnd()
}

/**
 * 挂载目标提示行（caps 路径用；旧路径仍用 [extraMountPromptLines] 保持逐字兼容）。
 * [canReadFiles] = capabilities.hasReadbackTool：没有可用读/编辑/shell 工具时，
 * 挂载行不指引「读文件」，只说挂载存在 —— 不虚构可回读能力。
 */
fun workspaceMountPromptLines(
    exposedTargets: Set<String>,
    canReadFiles: Boolean,
    capabilities: WorkspaceRequestCapabilities? = null,
): String = buildString {
    append(deviceDirectoryPromptLines(exposedTargets))
    val skillWireName = if (capabilities != null) capabilities.useSkillWireName else BuiltinToolIds.USE_SKILL
    if ("/skills" in exposedTargets) {
        if (canReadFiles) {
            appendLine("- The skills directory is mounted at `/skills`. Each skill is a subdirectory `/skills/<directory-name>/` containing a `SKILL.md` (with `name` and `description` frontmatter) plus any supporting files. Read a skill's `SKILL.md` before using it, and follow its instructions.")
        } else if (skillWireName != null) {
            appendLine("- The skills directory is mounted at `/skills`, but no file-reading tool is enabled; use `$skillWireName` for installed skills.")
        } else {
            appendLine("- The skills directory is mounted at `/skills`, but no file-reading tool is enabled.")
        }
    } else if (skillWireName != null) {
        appendLine("- This workspace does not mount `/skills`. Use `$skillWireName` for installed skills.")
    } else {
        appendLine("- This workspace does not mount `/skills`.")
    }
    append(builtinSkillsMountGuidance(exposedTargets, capabilities?.shellReady ?: true))
    if ("/upload" in exposedTargets) {
        if (canReadFiles) {
            appendLine("- Files the user uploaded are mounted at `/upload`. Treat `/upload` as READ-ONLY: read uploaded files from `/upload/<file-name>`, but never modify, overwrite, or delete anything there. If you need to change an uploaded file, copy it into `/workspace` first and edit the copy.")
        } else {
            appendLine("- Files the user uploaded are mounted at `/upload`, but no file-reading tool is enabled.")
        }
    } else {
        appendLine("- This workspace does not mount `/upload`. Chat attachments are provided in the conversation text, not as files under `/upload`.")
    }
    val outputDir = WorkspaceRequestCapabilities.TOOL_OUTPUTS_GUEST_PATH
    if (outputDir in exposedTargets) {
        val isRemote = capabilities?.remoteEnabled == true
        val hasSubagentRuns = "/subagent_runs" in exposedTargets
        if (capabilities != null && capabilities.readbackStableId != null) {
            val guidance = when (capabilities.readbackStableId) {
                BuiltinToolIds.WORKSPACE_SHELL, BuiltinToolIds.BASH ->
                    "Use the shell to read parts of those files (for example with `head`, `sed`, or `grep`) as directed in the tool result."
                BuiltinToolIds.WORKSPACE_READ_FILE ->
                    "Use the file read tool with the path and `offset` / `nextOffset` reported in the tool result to read it in chunks."
                BuiltinToolIds.STR_REPLACE_EDITOR ->
                    "Use the file editor tool with `command=\"view\"` and `view_range` as directed in the tool result to read it in chunks."
                else -> "Follow the instructions in the tool result to read those files."
            }
            if (isRemote) {
                val subagentClause = if (hasSubagentRuns) " (and subagent logs at `/subagent_runs`)" else ""
                appendLine("- Truncated tool output may be saved on the phone at `$outputDir`$subagentClause. Remote shell commands cannot access these phone-local files. $guidance")
            } else {
                appendLine("- Truncated tool output may be saved at `$outputDir`. $guidance")
            }
        } else if (capabilities == null && canReadFiles) {
            appendLine("- Truncated tool output may be saved at `/tool_outputs`. Use the shell to read those files if a tool result says the full output was saved there.")
        } else if (isRemote) {
            val subagentClause = if (hasSubagentRuns) " or `/subagent_runs`" else ""
            appendLine("- `$outputDir` is mounted on the phone for saved tool outputs, but no local file-reading tool is enabled to read them (remote shell commands cannot access `$outputDir`$subagentClause).")
        } else {
            appendLine("- `/tool_outputs` is mounted for saved tool outputs, but no file-reading or shell tool is enabled to read them.")
        }
    }
}

/** Fixed confinement line: only the selected directory exists under `/workspace`. */
fun workspaceScopePromptLine(filesScope: String, remoteEnabled: Boolean = false): String {
    val path = me.rerere.workspace.WorkspaceFilesScope.guestPath(filesScope)
    if (remoteEnabled) {
        return "- Working-directory confinement is active for `$path`: file tools are restricted to `$path` " +
            "(exposed phone-local `/tool_outputs` is a separate read-only exception). " +
            "Remote shell commands start in this subdirectory but execute directly under the remote SSH account " +
            "without OS-level sandbox isolation; keep all operations within `$path`.\n"
    }
    return "- You are confined to `$path`. Nothing else under `/workspace` exists for you, " +
        "and there are no other workspace files to look for. Keep all work inside `$path`; " +
        "anything written elsewhere under `/workspace` is not saved.\n"
}

/** Management read-only guidance, not an OS/PRoot write restriction. Only actual exposure. */
fun builtinSkillsMountGuidance(exposedTargets: Set<String>, shellReady: Boolean = true): String {
    if ("/builtin_skills" !in exposedTargets) return ""
    val policyTail = if (shellReady) {
        "This is a management policy, not an OS restriction; shell writes can modify the bound source.\n"
    } else {
        "This is a management policy.\n"
    }
    return "- Packaged skills are mounted separately at `/builtin_skills/<directory-name>/`. " +
        "Treat this tree as READ-ONLY: copy a skill to `/skills` to customize it. " +
        "User skills take precedence by frontmatter name, not by directory name. " +
        policyTail
}

/** Only validated guest aliases, never source host paths. */
fun deviceDirectoryPromptLines(exposedTargets: Set<String>): String {
    val paths = exposedTargets.filter { it.matches(Regex("/device/[a-z][a-z0-9_-]{0,31}")) }.sorted()
    if (paths.isEmpty()) return ""
    return "- Connected phone directories: " + paths.joinToString(", ") { "`$it`" } +
        ". Writes and deletes immediately modify the ORIGINAL phone files. " +
        "There is no staging, commit, or automatic rollback. Stay within these connected directories.\n"
}

/**
 * workspace reminder 组装的唯一入口（transformer 与测试共用）。
 * [capabilities] 非 null → 真实快照（wire 名清单 + 挂载可见性 + 回读措辞）；
 * null → 旧行为：按 [harnessMinimal] 固定工具清单 + [extraMountPromptLines] 原文。
 *
 * 用户自定义 systemPrompt 不强制投影：模板里没有 {{available_tools}} 就只替换原占位符。
 */
/**
 * `{{rootfs_environment}}` 的内容：Rootfs 实际使用的 shell 与发行版，每项一行（以换行结尾）；未知时为空。
 * 写进提示是为了让模型按实际环境写命令（Alpine 没有 bash、用 apk）。
 */
fun rootfsEnvironmentPromptLines(environment: me.rerere.workspace.RootfsEnvironment?): String {
    if (environment == null) return ""
    if (environment.shell == "ssh") {
        return buildString {
            appendLine("- Workspace storage is directly linked to a remote computer folder via SSH/SFTP (`/workspace` maps to the computer directory).")
            appendLine("- Shell commands execute directly on the remote computer.")
        }
    }
    return buildString {
        environment.distro?.let {
            appendLine("- The Rootfs distribution is $it. Use its native package manager when you need to install missing tools.")
        }
        if (environment.shell == "/bin/bash") {
            appendLine("- Shell commands run with `/bin/bash`.")
        } else {
            appendLine(
                "- Shell commands run with `${environment.shell}`, a POSIX shell. Bash is not installed, " +
                    "so avoid bash-only syntax such as arrays, here-strings (`<<<`) and brace expansion."
            )
        }
    }
}

fun workspaceReminderPrompt(
    workspaceName: String,
    harnessMinimal: Boolean,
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
): String {
    if (capabilities?.promptLanguage != null) {
        return bookReminderPrompt(capabilities.promptLanguage, workspaceName, cwd, overrides, capabilities, texts)
    }
    val effectiveHarnessMinimal = capabilities?.harnessMinimal ?: harnessMinimal
    val effectiveShellReady = if (remoteEnabled) true else (capabilities?.shellReady ?: shellReady)
    val spec = BuiltinToolCatalog.require(
        if (effectiveHarnessMinimal) BuiltinToolIds.HARNESS_MINIMAL_REMINDER else BuiltinToolIds.WORKSPACE_REMINDER,
    )
    val remoteContext = if (remoteEnabled) {
        buildRemotePromptContext(
            rawRemotePath = remotePath,
            filesScope = capabilities?.filesScope,
            hidePath = hideRemotePath,
        )
    } else {
        null
    }
    val defaultTemplate = when {
        remoteEnabled ->
            if (effectiveHarnessMinimal) REMOTE_HARNESS_MINIMAL_REMINDER_TEMPLATE else REMOTE_WORKSPACE_REMINDER_TEMPLATE
        !effectiveShellReady ->
            if (effectiveHarnessMinimal) LIGHT_HARNESS_MINIMAL_REMINDER_TEMPLATE else LIGHT_WORKSPACE_REMINDER_TEMPLATE
        else ->
            spec.defaultSystemPrompt.orEmpty()
    }
    val customTemplate = overrides[spec.id]?.systemPrompt?.takeIf { it.isNotBlank() }
    val template = customTemplate ?: defaultTemplate
    val effectiveEnvironment = when {
        remoteContext != null -> remoteEnvironmentPromptLines(remoteContext, isBookMode = false)
        !effectiveShellReady -> ""
        else -> rootfsEnvironment
    }
    val codemodeBlock = capabilities?.codemodeCatalogBlock
        ?.takeIf { capabilities.codemodeMode != me.rerere.rikkihub.data.db.entity.CodemodeMode.OFF && it.isNotBlank() }
    val rawExtraMounts = if (capabilities == null) {
        extraMountPromptLines(exposedTargets, remoteEnabled = remoteEnabled)
    } else {
        capabilities.filesScope?.let { workspaceScopePromptLine(it, remoteEnabled = remoteEnabled) }.orEmpty() +
            workspaceMountPromptLines(
                exposedTargets = capabilities.exposedTargets,
                canReadFiles = capabilities.hasReadbackTool,
                capabilities = capabilities,
            )
    }
    val templateHasExtraMounts = "{{extra_mounts}}" in template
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
    ) + mapOf(
        WORKSPACE_TOOLS_PLACEHOLDER to
            availableWorkspaceToolsBlockInternal(capabilities, effectiveHarnessMinimal, remoteContext, effectiveShellReady),
        ROOTFS_ENVIRONMENT_PLACEHOLDER to effectiveEnvironment,
    )
    // 本地工作区没有用户覆写时，系统提示取当前模板的文字（无 Linux 轻量模式使用专用 prompt.*_light 键，远程工作区仍用代码常量）
    val templateKey = if (!effectiveShellReady) {
        if (effectiveHarnessMinimal) "prompt.harness_minimal_reminder_light"
        else "prompt.workspace_reminder_light"
    } else {
        "tool.${spec.id}.system_prompt"
    }
    val rendered = if (customTemplate == null && !remoteEnabled && texts.has(templateKey)) {
        texts.text(templateKey, placeholders).trim()
    } else {
        interpolateToolText(text = template, placeholders = placeholders).trim()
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

/** 作品模式的系统提示：模板与环境说明都用所选语言。 */
private fun bookReminderPrompt(
    language: BookPromptLanguage,
    workspaceName: String,
    cwd: String?,
    overrides: Map<String, ToolOverride>,
    capabilities: WorkspaceRequestCapabilities,
    texts: PromptTexts = PromptTexts.ORIGINAL_EN,
): String {
    val spec = BookToolPrompts.reminder(language)
    val remoteContext = if (capabilities.remoteEnabled) {
        buildRemotePromptContext(capabilities.remotePath, capabilities.filesScope)
    } else {
        null
    }
    val defaultTemplate = if (remoteContext != null) {
        BookToolPrompts.remoteReminderTemplate(language, capabilities.wireNameOf(BuiltinToolIds.BOOK_CONTENTS))
    } else {
        spec.defaultSystemPrompt.orEmpty()
    }
    val customTemplate = overrides[spec.id]?.systemPrompt?.takeIf { it.isNotBlank() }
    val template = customTemplate ?: defaultTemplate
    val chinese = language == BookPromptLanguage.ZH
    val scope = capabilities.filesScope?.let { path ->
        if (chinese) BookToolPrompts.zhScopeLine(me.rerere.workspace.WorkspaceFilesScope.guestPath(path), capabilities.remoteEnabled)
        else workspaceScopePromptLine(path, remoteEnabled = capabilities.remoteEnabled)
    }.orEmpty()
    val mounts = if (chinese) {
        BookToolPrompts.zhMountLines(
            exposedTargets = capabilities.exposedTargets,
            canReadFiles = capabilities.hasReadbackTool,
            remoteEnabled = capabilities.remoteEnabled,
            useSkillWireName = capabilities.useSkillWireName,
        )
    } else {
        workspaceMountPromptLines(capabilities.exposedTargets, capabilities.hasReadbackTool, capabilities)
    }
    val envLines = when {
        remoteContext != null && chinese -> BookToolPrompts.zhRootfsLines(remoteContext, isBookMode = true)
        remoteContext != null -> remoteEnvironmentPromptLines(remoteContext, isBookMode = true)
        chinese -> BookToolPrompts.zhRootfsLines(capabilities.rootfsEnvironment)
        else -> capabilities.rootfsEnvironment
    }
    val codemodeBlock = capabilities.codemodeCatalogBlock
        .takeIf { capabilities.codemodeMode != me.rerere.rikkihub.data.db.entity.CodemodeMode.OFF && it.isNotBlank() }
    val templateHasExtraMounts = "{{extra_mounts}}" in template
    val effectiveExtraMounts = if (codemodeBlock != null && templateHasExtraMounts) {
        codemodeBlock.trimEnd() + "\n" + scope + mounts
    } else {
        scope + mounts
    }
    val placeholders = builtinToolPlaceholders(cwd = cwd, workspaceName = workspaceName, extraMounts = effectiveExtraMounts) + mapOf(
        WORKSPACE_TOOLS_PLACEHOLDER to BookToolPrompts.availableTools(language, capabilities),
        ROOTFS_ENVIRONMENT_PLACEHOLDER to envLines,
    )
    val effectivePlaceholders = if (chinese) placeholders + ("cwd_line" to BookToolPrompts.zhCwdLine(cwd)) else placeholders
    val templateKey = "tool.${spec.id}.system_prompt"
    var prompt = if (customTemplate == null && remoteContext == null && texts.has(templateKey)) {
        texts.text(templateKey, effectivePlaceholders).trim()
    } else {
        interpolateToolText(text = template, placeholders = effectivePlaceholders).trim()
    }
    val end = "</workspace>"
    if (codemodeBlock != null && !templateHasExtraMounts) {
        prompt = if (prompt.endsWith(end)) {
            prompt.removeSuffix(end).trimEnd() + "\n" + codemodeBlock.trim() + "\n" + end
        } else {
            prompt + "\n" + codemodeBlock.trim()
        }
    }
    if (!capabilities.bookLocked) return prompt
    // 定稿锁的一句加在模板之外（模板可能被用户改过）
    val line = me.rerere.rikkihub.data.ai.tools.BookLockPrompts.reminderLine(language)
    return if (prompt.endsWith(end)) prompt.removeSuffix(end).trimEnd() + "\n" + line + "\n" + end else prompt + "\n" + line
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
            BuiltinToolIds.STR_REPLACE_EDITOR ->
                "Use `codemode` with `$wireName({ path: \"$path\", command: \"view\", view_range: [1, 200] })`."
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
        BuiltinToolIds.STR_REPLACE_EDITOR ->
            "Use `$wireName` with `path=\"$path\"`, `command=\"view\"` and `view_range` to read by line. " +
                "Lines longer than 16,000 characters are clipped."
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
