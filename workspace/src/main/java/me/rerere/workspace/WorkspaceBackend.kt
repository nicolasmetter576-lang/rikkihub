package me.rerere.workspace

import kotlinx.serialization.Serializable
import java.io.InputStream
import java.io.OutputStream
import java.io.File

/**
 * Mount selection for rootfs paths and command execution: exposed host trees by target
 * plus enabled device directories (re-validated by the backend before binding). Aliases in
 * [unavailableDeviceAliases] (permission missing / source gone) are bound to an explanatory
 * note file so `/device/<alias>` never silently falls back to the rootfs.
 */
@Serializable
data class WorkspaceMountSelection(
    val exposedTargets: Set<String> = WorkspaceManager.OPTIONAL_AGENT_MOUNT_TARGETS,
    val deviceMounts: List<WorkspaceDeviceMountSpec> = emptyList(),
    val unavailableDeviceAliases: List<String> = emptyList(),
    /** FILES-relative directory the agent is confined to ([WorkspaceFilesScope]); null = whole FILES area. */
    val filesScope: String? = null,
    /** When false (lightweight no-Linux workspace), system paths outside /workspace, mounts & /device are refused. */
    val allowSystemRootfs: Boolean = true,
)

/** A user-approved device directory: alias + absolute shared-storage path. */
@Serializable
data class WorkspaceDeviceMountSpec(val id: String, val alias: String, val sourcePath: String)

/** Interactive bash inside the workspace rootfs (persistent bash, App/Web terminals). */
@Serializable
data class WorkspaceShellRequest(
    val rows: Int = 24,
    val columns: Int = 80,
    val mounts: WorkspaceMountSelection = WorkspaceMountSelection(),
    val extraEnv: Map<String, String> = emptyMap(),
    val shellCompatibilityMode: Boolean = false,
    val patchOptions: RootfsPatchOptionsSpec = RootfsPatchOptionsSpec(),
    /** When true, remote shells exit immediately if changing into the target workspace directory fails. */
    val requireInitialCwd: Boolean = false,
    /** When true (e.g. persistent AI bash tool), disables shell history persistence via HISTFILE=/dev/null. */
    val disableHistory: Boolean = false,
)

/** Serializable mirror of [RootfsPatchOptions] fields that callers may choose. */
@Serializable
data class RootfsPatchOptionsSpec(
    val nameservers: List<String> = emptyList(),
)

/** A running interactive shell inside the workspace rootfs. */
interface WorkspacePty : AutoCloseable {
    val exitCode: Int?
    /** True when the remote transport dropped unexpectedly without an explicit local close or exit status. */
    val connectionLost: Boolean get() = false
    suspend fun write(bytes: ByteArray)
    fun available(): Int
    fun read(buffer: ByteArray): Int
    fun resize(rows: Int, columns: Int)
    suspend fun awaitExit(): Int
    suspend fun awaitClosed(timeoutMillis: Long = 5_000L): Boolean
    /** Attaches a readable/writable PTY/socket FD for Termux terminal rendering. */
    fun attachTerminalFd(): android.os.ParcelFileDescriptor =
        throw UnsupportedOperationException("Terminal FD attach is not supported")
}

/** Everything the app needs from the workspace runtime ([LocalWorkspaceBackend] = [WorkspaceManager] + PRoot). */
interface WorkspaceBackend {
    fun ensureWorkspace(root: String)
    /** Host directory of the FILES area. */
    fun filesDir(root: String): File
    fun hasRootfs(root: String): Boolean
    /** Shell and distribution of the installed rootfs; null when no rootfs is installed. */
    fun rootfsEnvironment(root: String): RootfsEnvironment? = null
    /** True when the workspace directory exists in the runtime (does not create it). */
    fun workspaceExists(root: String): Boolean
    fun deleteWorkspace(root: String): Boolean
    fun cleanupAllTempDirs()

    fun listFiles(root: String, path: String = "", area: WorkspaceStorageArea = WorkspaceStorageArea.FILES): List<WorkspaceFileEntry>
    fun stat(root: String, path: String, area: WorkspaceStorageArea = WorkspaceStorageArea.FILES): WorkspacePathInfo
    fun readText(root: String, path: String): String
    fun readTextSnapshot(root: String, path: String, area: WorkspaceStorageArea = WorkspaceStorageArea.FILES): WorkspaceTextSnapshot
    /**
     * Lightweight single-file check for editor polling: returns the new snapshot when the file's revision
     * differs from [expectedRevision], or `null` when unchanged or unavailable as editable text (not found,
     * directory, too large, binary/non-UTF-8). Transport/session errors propagate so callers can handle or evict.
     */
    fun checkFileChanged(
        root: String,
        path: String,
        expectedRevision: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): WorkspaceTextSnapshot? = try {
        readTextSnapshot(root, path, area).takeIf { it.revision != expectedRevision }
    } catch (e: WorkspaceFileOperationException) {
        when (e.code) {
            WorkspaceFileOperationException.FILE_NOT_FOUND,
            WorkspaceFileOperationException.FILE_NOT_FILE,
            WorkspaceFileOperationException.CONTENT_TOO_LARGE,
            WorkspaceFileOperationException.FILE_NOT_UTF8,
            WorkspaceFileOperationException.FILE_NOT_TEXT,
            -> null
            else -> throw e
        }
    }
    fun writeTextWithRevision(
        root: String,
        path: String,
        text: String,
        expectedRevision: String,
        guard: WorkspaceTextWriteGuard? = null,
    ): WorkspaceTextWriteResult
    fun mkdir(root: String, path: String, area: WorkspaceStorageArea = WorkspaceStorageArea.FILES): WorkspaceFileEntry
    fun createFile(root: String, path: String, text: String = ""): WorkspaceFileEntry
    fun createDirectory(root: String, path: String): WorkspaceFileEntry
    fun createDirectory(root: String, path: String, area: WorkspaceStorageArea): WorkspaceFileEntry =
        if (area == WorkspaceStorageArea.FILES) createDirectory(root, path) else mkdir(root, path, area)
    fun writeText(root: String, path: String, text: String, overwrite: Boolean = true): WorkspaceFileEntry
    fun importFile(root: String, destinationPath: String, area: WorkspaceStorageArea, fileName: String, inputStream: InputStream): WorkspaceFileEntry
    suspend fun importFolder(root: String, destinationPath: String, area: WorkspaceStorageArea, treeRoot: WorkspaceImportNode): WorkspaceImportResult
    suspend fun exportArchive(root: String, paths: List<String>, area: WorkspaceStorageArea, outputStream: OutputStream): WorkspaceArchiveResult
    suspend fun extractArchive(
        root: String,
        path: String,
        area: WorkspaceStorageArea,
        password: CharArray?,
        nameEncoding: String?,
        onProgress: (WorkspaceExtractProgress) -> Unit,
    ): WorkspaceExtractResult
    fun fileSize(root: String, path: String, area: WorkspaceStorageArea = WorkspaceStorageArea.FILES): Long
    /** Local host file behind a workspace entry when stored directly on this device; null for remote backends. */
    fun resolveLocalFile(root: String, path: String, area: WorkspaceStorageArea = WorkspaceStorageArea.FILES): File? = null
    fun exportFile(root: String, path: String, area: WorkspaceStorageArea, outputStream: OutputStream)

    fun rootfsFileSize(root: String, path: String, mounts: WorkspaceMountSelection): Long
    fun exportRootfsFile(root: String, path: String, outputStream: OutputStream, mounts: WorkspaceMountSelection)
    fun <T> readRootfsFileBounded(
        root: String, path: String, maxBytes: Long, mounts: WorkspaceMountSelection, read: (InputStream) -> T,
    ): T
    /**
     * Optional read-only remote SHA-256 digest (64 lowercase hex chars) of a regular rootfs file.
     * Returns `null` when unsupported, when the target is missing/non-regular/symlink, or on any fallback;
     * callers seamlessly fall back to [readRootfsFileBounded]. Never wakes a paused sandbox.
     */
    fun rootfsFileSha256OrNull(root: String, path: String, mounts: WorkspaceMountSelection): String? = null
    fun rootfsStat(root: String, path: String, mounts: WorkspaceMountSelection): WorkspacePathInfo
    /** Host file behind a guest path, for backends whose files live on this device; null when there is none. */
    fun resolveRootfsFile(root: String, path: String, mounts: WorkspaceMountSelection): java.io.File? = null
    fun listRootfs(root: String, path: String, mounts: WorkspaceMountSelection): List<WorkspaceFileEntry>
    fun writeRootfsText(
        root: String,
        path: String,
        text: String,
        overwrite: Boolean,
        mounts: WorkspaceMountSelection,
        createMissingParents: Boolean = false,
    ): WorkspaceFileEntry
    fun deleteRootfsFile(root: String, path: String, mounts: WorkspaceMountSelection = WorkspaceMountSelection()): Boolean = false

    fun deleteFile(root: String, path: String, recursive: Boolean = false, area: WorkspaceStorageArea = WorkspaceStorageArea.FILES): Boolean
    suspend fun deleteFiles(root: String, paths: List<String>, area: WorkspaceStorageArea = WorkspaceStorageArea.FILES): WorkspaceDeleteResult
    fun moveFile(root: String, source: String, target: String, overwrite: Boolean = false): WorkspaceFileEntry
    /** FILES only; target must not exist. */
    fun copyFile(root: String, source: String, target: String): WorkspaceFileEntry
    /**
     * FILES only: move or copy [paths] into folder [targetDir] of [targetRoot] (may be [sourceRoot]),
     * keeping names and renaming to "name (n)" on a clash; per-item results, never overwrites.
     */
    suspend fun transferFiles(
        sourceRoot: String,
        paths: List<String>,
        targetRoot: String,
        targetDir: String,
        mode: WorkspaceTransferMode,
        onProgress: (WorkspaceTransferProgress) -> Unit = {},
    ): WorkspaceTransferResult
    /** Copies [paths] of a host folder [sourceRoot] into [area] of workspace [root] (file manager import). */
    suspend fun importFromHost(
        sourceRoot: java.io.File,
        paths: List<String>,
        root: String,
        area: WorkspaceStorageArea,
        targetDir: String,
        onProgress: (WorkspaceTransferProgress) -> Unit = {},
    ): WorkspaceTransferResult
    /** Copies all of the host folder [sourceDir] into [area]/[targetDir] of workspace [root] as a new folder [name]. */
    suspend fun importFolderFromHost(
        sourceDir: java.io.File,
        name: String,
        root: String,
        area: WorkspaceStorageArea,
        targetDir: String,
        onProgress: (WorkspaceTransferProgress) -> Unit = {},
    ): WorkspaceTransferItemResult
    fun glob(root: String, pattern: String, path: String = ""): List<WorkspaceFileEntry>
    fun grep(root: String, query: String, path: String = "", regex: Boolean = false, ignoreCase: Boolean = true,
             includeGlob: String? = null): List<WorkspaceSearchMatch>

    fun executeCommand(
        root: String,
        command: String,
        cwd: String = "",
        timeoutMillis: Long = WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS,
        stdin: ByteArray? = null,
        mounts: WorkspaceMountSelection = WorkspaceMountSelection(),
        shellCompatibilityMode: Boolean = false,
    ): WorkspaceCommandResult

    fun installRootfs(root: String, url: String, onProgress: (RootfsInstallProgress) -> Unit = {})

    fun openShell(root: String, request: WorkspaceShellRequest): WorkspacePty

    fun openSubprocess(root: String, request: WorkspaceSubprocessRequest): WorkspaceSubprocess

    /** Returns false when the workspace's remote shell is non-POSIX (e.g. Windows cmd.exe / PowerShell). */
    fun supportsPersistentPosixShell(root: String): Boolean = true

    /** Human-readable shell dialect name when [supportsPersistentPosixShell] is false, or null for POSIX. */
    fun nonPosixRemoteShellLabel(root: String): String? = null
}
