package me.rerere.workspace.ssh

import me.rerere.workspace.WorkspaceFileOperationException
import me.rerere.workspace.WorkspaceFilesScope
import me.rerere.workspace.WorkspaceManager

/**
 * Pure path normalization and boundary checks for remote SSH/SFTP workspaces.
 * Supports POSIX (`/home/user/proj`) and Windows OpenSSH SFTP (`C:/Users/...` or `/C:/Users/...`).
 */
object SshRemotePaths {
    private val WINDOWS_DRIVE_PREFIX = Regex("^/?[A-Za-z]:(/.*)?$")
    private val WINDOWS_DRIVE_ROOT = Regex("^(/?[A-Za-z]:)/?$")
    private val WINDOWS_DRIVE_BARE = Regex("^/?[A-Za-z]:$")
    private val WINDOWS_DRIVE_RELATIVE = Regex("^/?[A-Za-z]:[^/].*$")
    private val STRICT_WINDOWS_ABSOLUTE = Regex("^/?[A-Za-z]:/.*$")
    private val ROOT_WIN_PREFIX = Regex("^/[A-Za-z]:(/.*)?$")

    private val REMOTE_SCOPED_LOCAL_MOUNTS = setOf("/tool_outputs")
    private val REMOTE_UNSCOPED_LOCAL_MOUNTS = setOf("/tool_outputs", "/subagent_runs")

    sealed interface LocalMountClassification {
        data class PhoneLocalReadOnly(val cleanGuest: String) : LocalMountClassification
        data class ProceedRemote(val cleanGuest: String) : LocalMountClassification
        data class Rejected(val message: String) : LocalMountClassification
    }

    fun normalizeRemoteBase(raw: String): String {
        val replaced = raw.replace('\\', '/').trim()
        require(replaced.isNotEmpty() && '\u0000' !in replaced) { "Remote directory path is required" }
        require(!WINDOWS_DRIVE_RELATIVE.matches(replaced)) { "Drive-relative Windows path is not allowed: $raw" }
        val normalized = when {
            replaced == "/" -> "/"
            WINDOWS_DRIVE_ROOT.matches(replaced) -> WINDOWS_DRIVE_ROOT.matchEntire(replaced)!!.groupValues[1] + "/"
            else -> replaced.trimEnd('/')
        }
        require(normalized.split('/').none { it == ".." }) { "Remote base path cannot contain '..'" }
        return normalized
    }

    /** True for bare or drive-relative Windows inputs (`C:`, `/C:`, `C:foo`, `/C:foo`). */
    fun isWindowsDriveRelativePath(raw: String): Boolean {
        val replaced = raw.replace('\\', '/').trim()
        return WINDOWS_DRIVE_BARE.matches(replaced) || WINDOWS_DRIVE_RELATIVE.matches(replaced)
    }

    /** True only for explicit Windows absolute paths with a slash after the drive colon (`C:/`, `C:\`, `/C:/`, `C:/a/b`). */
    fun isStrictWindowsAbsolutePath(raw: String): Boolean {
        val replaced = raw.replace('\\', '/').trim()
        return STRICT_WINDOWS_ABSOLUTE.matches(replaced)
    }

    /** Validates that a user-provided remote path is explicit and absolute (rejects `~`, relative, bare `C:`, `/C:`, `C:foo`, `/C:foo`, `..`). */
    fun isAbsoluteRemotePath(raw: String): Boolean {
        val replaced = raw.replace('\\', '/').trim()
        if (replaced.isEmpty() || '\u0000' in replaced) return false
        if (replaced == "~" || replaced.startsWith("~/")) return false
        if (isWindowsDriveRelativePath(replaced)) return false
        if (replaced.split('/').any { it == ".." }) return false
        return replaced.startsWith("/") || STRICT_WINDOWS_ABSOLUTE.matches(replaced)
    }

    /**
     * Normalizes an external guest path for file tools. Rejects NUL, `..`, and (when [allowWindowsDrive])
     * bare/drive-relative Windows paths (`C:`, `/C:`, `C:foo`). Preserves trailing `/` on drive roots (`/C:/`).
     */
    fun normalizeExternalGuestPath(raw: String, allowWindowsDrive: Boolean = true): String {
        require('\u0000' !in raw) { "Invalid path" }
        val unified = raw.replace('\\', '/').trim()
        require(unified.isNotEmpty()) { "Path must be a non-empty string" }
        require(unified.split('/').none { it == ".." }) { "Path escapes workspace root: parent traversal is not allowed" }
        if (allowWindowsDrive && isWindowsDriveRelativePath(unified)) {
            throw IllegalArgumentException("Drive-relative Windows path is not allowed: $raw")
        }
        if (allowWindowsDrive && isStrictWindowsAbsolutePath(unified)) {
            val withLeadingSlash = if (unified.startsWith("/")) unified else "/$unified"
            val segments = withLeadingSlash.split('/').filter { it.isNotEmpty() && it != "." }
            val normalized = "/" + segments.joinToString("/")
            return if (segments.size == 1) "$normalized/" else normalized
        }
        require(unified.startsWith("/")) { "Invalid path: $raw" }
        val segments = unified.split('/').filter { it.isNotEmpty() && it != "." }
        return "/" + segments.joinToString("/")
    }

    /**
     * Case-insensitive `.book` metadata protection shared by `:workspace` and `:app`.
     * Protects `.book`, `.book/book.json`, and `.book/branches` itself; exempts only files under `.book/branches/<subpath>`.
     */
    fun isProtectedBookStructureRelative(relativePath: String): Boolean {
        val segments = relativePath.replace('\\', '/').trim().split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty()) return false
        if (!segments[0].equals(".book", ignoreCase = true)) return false
        if (segments.size >= 3 && segments[1].equals("branches", ignoreCase = true)) return false
        return true
    }

    /** Strips only an exact `/workspace` or `/workspace/` virtual prefix without corrupting `/workspace-project`. */
    fun stripVirtualWorkspacePrefix(raw: String?): String {
        val unified = raw?.replace('\\', '/')?.trim().orEmpty()
        val root = WorkspaceManager.ROOTFS_WORKSPACE_DIR
        return when {
            unified == root -> ""
            unified.startsWith("$root/") -> unified.removePrefix("$root/")
            else -> unified
        }
    }

    /**
     * True when the remote bound directory itself sits on `/` or collides with virtual guest mount namespaces
     * (`/workspace`, `/device`, `/skills`, `/builtin_skills`, `/upload`, `/tool_outputs`, `/subagent_runs`).
     * In those cases file tools should only guide `/workspace/<rel>`.
     */
    fun hasVirtualNamespaceConflict(remoteBase: String): Boolean {
        val cleanBase = runCatching { normalizeRemoteBase(remoteBase) }.getOrNull() ?: return true
        val sftpBase = toSftpPath(cleanBase)
        val trimmed = if (sftpBase == "/") "/" else sftpBase.trimEnd('/')
        if (trimmed == "/") return true
        val ws = WorkspaceManager.ROOTFS_WORKSPACE_DIR
        if (trimmed == ws || trimmed.startsWith("$ws/")) return true
        if (trimmed == "/device" || trimmed.startsWith("/device/")) return true
        return WorkspaceManager.OPTIONAL_AGENT_MOUNT_TARGETS.any { target ->
            trimmed == target || trimmed.startsWith("$target/")
        }
    }

    /** Computes the parent directory for App/Web directory browsing and SFTP listing, preserving drive roots (`/C:/` / `C:/`). */
    fun parentRemotePath(current: String): String? {
        val replaced = current.replace('\\', '/').trim()
        if (replaced.isEmpty() || replaced == "/") return null
        if (WINDOWS_DRIVE_ROOT.matches(replaced)) return null
        val clean = replaced.trimEnd('/')
        if (clean.isEmpty() || clean == "/") return null
        if (WINDOWS_DRIVE_ROOT.matches(clean)) return null
        val idx = clean.lastIndexOf('/')
        if (idx < 0) return null
        if (idx == 0) return "/"
        val parent = clean.substring(0, idx)
        return if (WINDOWS_DRIVE_ROOT.matches(parent)) "$parent/" else parent
    }

    /** Normalizes a workspace-relative path (`""` for root). Rejects `\u0000` and `..` traversal. */
    fun normalizeRelative(path: String): String {
        require('\u0000' !in path) { "Path contains invalid character" }
        val cleaned = path.replace('\\', '/').trim().trim('/')
        if (cleaned.isEmpty() || cleaned == ".") return ""
        val segments = cleaned.split('/')
        val out = ArrayList<String>(segments.size)
        for (segment in segments) {
            when (segment) {
                "", "." -> continue
                ".." -> throw WorkspaceFileOperationException(
                    WorkspaceFileOperationException.INVALID_PATH,
                    "Path escapes workspace root: $path",
                )
                else -> out += segment
            }
        }
        return out.joinToString("/")
    }

    fun joinRemote(base: String, relative: String): String {
        val cleanBase = normalizeRemoteBase(base)
        val rel = normalizeRelative(relative)
        if (rel.isEmpty()) return cleanBase
        return if (cleanBase.endsWith('/')) "$cleanBase$rel" else "$cleanBase/$rel"
    }

    fun isWindowsDrivePath(path: String): Boolean = WINDOWS_DRIVE_PREFIX.matches(path.replace('\\', '/').trim())

    /** Formats a path for SFTP `ls`/`stat`/`put`/`get` (Windows OpenSSH expects `/C:/...`). */
    fun toSftpPath(path: String): String {
        val slash = path.replace('\\', '/').trim()
        require(!WINDOWS_DRIVE_RELATIVE.matches(slash)) { "Drive-relative Windows path is not allowed: $path" }
        val withDriveSlash = if (WINDOWS_DRIVE_ROOT.matches(slash)) {
            WINDOWS_DRIVE_ROOT.matchEntire(slash)!!.groupValues[1] + "/"
        } else {
            slash
        }
        return if (withDriveSlash.length >= 2 && withDriveSlash[0].isLetter() && withDriveSlash[1] == ':') {
            "/$withDriveSlash"
        } else {
            withDriveSlash
        }
    }

    /**
     * JSch expands `*` and `?` and drops `\` escapes in the paths of almost every SFTP call (`rm`, `rmdir`, `rename`,
     * `get`, `put`, `stat`, `lstat`, `ls`, ...), so a name like `Why?.md` could stand for other files. This escapes a path
     * so it names exactly one file. Not for `mkdir` and `realpath`, which send the path as is.
     */
    fun sftpLiteral(path: String): String =
        path.replace("\\", "\\\\").replace("*", "\\*").replace("?", "\\?")

    /** Formats a path for POSIX remote shell `cd`. */
    fun toShellCwd(path: String): String {
        val slash = path.replace('\\', '/')
        return if (ROOT_WIN_PREFIX.matches(slash)) slash.removePrefix("/") else slash
    }

    /** Formats a path for Windows cmd.exe / PowerShell (`C:\...`, preserving `C:\` for drive root). */
    fun toWindowsShellCwd(path: String): String {
        val normalized = normalizeRemoteBase(path)
        val noLeadingSlash = if (ROOT_WIN_PREFIX.matches(normalized)) normalized.removePrefix("/") else normalized
        return noLeadingSlash.replace('/', '\\')
    }

    fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\"'\"'") + "'"

    /** PowerShell single-quoted literal escaping ASCII `'` as well as Unicode curly single-quote delimiters. */
    fun powerShellQuote(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('\'')
        for (ch in value) {
            if (ch == '\'' || ch == '\u2018' || ch == '\u2019' || ch == '\u201A' || ch == '\u201B') {
                sb.append(ch).append(ch)
            } else {
                sb.append(ch)
            }
        }
        sb.append('\'')
        return sb.toString()
    }

    /** Quotes one argv token for Windows `cmd.exe` / MSVCRT command-line parsing (rejects control newlines/NUL). */
    fun cmdQuoteArg(value: String): String {
        require('\u0000' !in value && '\r' !in value && '\n' !in value) {
            "Windows cmd argument cannot contain NUL or newline characters"
        }
        if (value.isEmpty()) return "\"\""
        val needsQuotes = value.any { it.isWhitespace() || it in "\"&|<>^()%!" }
        if (!needsQuotes) return value
        val sb = StringBuilder(value.length + 4)
        sb.append('"')
        var backslashes = 0
        for (ch in value) {
            when (ch) {
                '\\' -> backslashes++
                '"' -> {
                    repeat(backslashes * 2 + 1) { sb.append('\\') }
                    sb.append('"')
                    backslashes = 0
                }
                else -> {
                    repeat(backslashes) { sb.append('\\') }
                    backslashes = 0
                    sb.append(ch)
                }
            }
        }
        repeat(backslashes * 2) { sb.append('\\') }
        sb.append('"')
        return sb.toString()
    }

    /**
     * Stage 1 (pure mount classification, before touching SSH pool):
     * - `/device` or `/device/...` -> always rejected on remote workspaces.
     * - Optional local mounts (`/skills`, `/builtin_skills`, `/upload`, `/tool_outputs`, `/subagent_runs`) ->
     *   allowed read-only ONLY when present in `mounts.exposedTargets ∩ remoteAllowed ∩ actualBindMounts`.
     * - Anything else -> proceeds to Stage 2 remote resolution against the actual SFTP target.
     */
    fun classifyLocalMountBeforeSsh(
        guestPath: String,
        mounts: me.rerere.workspace.WorkspaceMountSelection,
        hasBoundLocalMount: (cleanGuestPath: String, mounts: me.rerere.workspace.WorkspaceMountSelection, allowedTargets: Set<String>) -> Boolean,
    ): LocalMountClassification {
        val cleanGuest = normalizeExternalGuestPath(guestPath, allowWindowsDrive = true)
        if (cleanGuest == "/device" || cleanGuest.startsWith("/device/")) {
            return LocalMountClassification.Rejected("Device directories are not available on remote workspaces: $guestPath")
        }
        val hitsOptionalMount = WorkspaceManager.OPTIONAL_AGENT_MOUNT_TARGETS.any { target ->
            cleanGuest == target || cleanGuest.startsWith("$target/")
        }
        if (hitsOptionalMount) {
            val allowed = if (mounts.filesScope != null) REMOTE_SCOPED_LOCAL_MOUNTS else REMOTE_UNSCOPED_LOCAL_MOUNTS
            return if (hasBoundLocalMount(cleanGuest, mounts, allowed)) {
                LocalMountClassification.PhoneLocalReadOnly(cleanGuest)
            } else {
                LocalMountClassification.Rejected("Path is not available in this remote workspace: $guestPath")
            }
        }
        return LocalMountClassification.ProceedRemote(cleanGuest)
    }

    /**
     * Stage 2: Resolves an already-normalized guest path against [remoteBase] and [filesScope].
     * Windows drive letters are compared case-insensitively while preserving remaining segment case.
     */
    fun resolveRemoteRelativeFromNormalizedGuest(
        remoteBase: String,
        cleanGuest: String,
        filesScope: String?,
    ): String? {
        val cleanBase = normalizeRemoteBase(remoteBase)
        val sftpBase = toSftpPath(cleanBase)
        val foldedBase = foldWindowsDriveLetter(sftpBase)
        val foldedBaseTrimmed = if (foldedBase == "/") "/" else foldedBase.trimEnd('/')
        val foldedGuest = foldWindowsDriveLetter(cleanGuest)

        val rel: String? = when {
            cleanGuest == WorkspaceManager.ROOTFS_WORKSPACE_DIR -> ""
            cleanGuest.startsWith("${WorkspaceManager.ROOTFS_WORKSPACE_DIR}/") ->
                cleanGuest.removePrefix("${WorkspaceManager.ROOTFS_WORKSPACE_DIR}/")
            isReservedLocalMountPath(cleanGuest) -> null
            foldedGuest == foldedBase || (foldedBaseTrimmed != "/" && foldedGuest == foldedBaseTrimmed) -> ""
            foldedBaseTrimmed != "/" && foldedGuest.startsWith("$foldedBaseTrimmed/") ->
                foldedGuest.removePrefix("$foldedBaseTrimmed/")
            else -> null
        }
        if (rel == null) return null
        if (filesScope != null) {
            require(WorkspaceFilesScope.contains(filesScope, rel)) {
                WorkspaceFilesScope.outsideMessage(filesScope)
            }
        }
        return rel
    }

    /**
     * Resolves an agent guest path (`/workspace/...` or `<remoteBase>/...`) into a relative path
     * inside `remoteBase`, enforcing [filesScope] if present. Returns null if the path is outside
     * `remoteBase` or belongs to a reserved local mount namespace.
     */
    fun resolveRemoteRelativeFromGuestPath(
        remoteBase: String,
        guestPath: String,
        filesScope: String?,
    ): String? {
        val cleanGuest = normalizeExternalGuestPath(guestPath, allowWindowsDrive = true)
        return resolveRemoteRelativeFromNormalizedGuest(remoteBase, cleanGuest, filesScope)
    }

    /**
     * Resolves a raw `cwd` passed to remote `workspace_shell` against the actual [remoteBase] and [filesScope].
     * Preserves `/workspace-project`, rejects scoped explicit `/workspace`, and rejects out-of-bounds paths.
     */
    fun resolveRemoteCommandCwd(
        remoteBase: String,
        rawCwd: String,
        filesScope: String?,
    ): String {
        require('\u0000' !in rawCwd) { "Invalid working directory" }
        val unified = rawCwd.replace('\\', '/').trim()
        if (unified.isEmpty() || unified == ".") {
            return filesScope.orEmpty()
        }
        if (isWindowsDriveRelativePath(unified)) {
            throw IllegalArgumentException("Drive-relative Windows working directory is not allowed: $rawCwd")
        }
        require(unified.split('/').none { it == ".." }) { "Working directory escapes workspace root: $rawCwd" }
        val rel = if (unified.startsWith("/") || isStrictWindowsAbsolutePath(unified)) {
            resolveRemoteRelativeFromGuestPath(remoteBase, unified, filesScope)
                ?: throw IllegalArgumentException(
                    if (filesScope != null) WorkspaceFilesScope.outsideMessage(filesScope)
                    else "Working directory is outside the connected remote directory: $rawCwd",
                )
        } else {
            val normalized = normalizeRelative(unified)
            if (filesScope != null) {
                require(WorkspaceFilesScope.contains(filesScope, normalized)) {
                    WorkspaceFilesScope.outsideMessage(filesScope)
                }
            }
            normalized
        }
        return rel
    }

    private fun foldWindowsDriveLetter(path: String): String =
        if (path.length >= 3 && path[0] == '/' && path[1].isLetter() && path[2] == ':') {
            "/${path[1].lowercaseChar()}${path.substring(2)}"
        } else {
            path
        }

    private fun isReservedLocalMountPath(cleanGuest: String): Boolean {
        if (cleanGuest == "/device" || cleanGuest.startsWith("/device/")) return true
        return WorkspaceManager.OPTIONAL_AGENT_MOUNT_TARGETS.any { target ->
            cleanGuest == target || cleanGuest.startsWith("$target/")
        }
    }
}
