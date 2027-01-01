package me.rerere.workspace.ssh

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsEnvironment
import me.rerere.workspace.RootfsInstallProgress
import me.rerere.workspace.WorkspaceArchiveResult
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceDeleteResult
import me.rerere.workspace.WorkspaceExtractProgress
import me.rerere.workspace.WorkspaceExtractResult
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceFileOperationException
import me.rerere.workspace.WorkspaceImportNode
import me.rerere.workspace.WorkspaceImportResult
import me.rerere.workspace.WorkspaceMountSelection
import me.rerere.workspace.WorkspaceFileTransfer
import me.rerere.workspace.WorkspacePathInfo
import me.rerere.workspace.WorkspacePty
import me.rerere.workspace.WorkspaceSearchMatch
import me.rerere.workspace.WorkspaceShellRequest
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.WorkspaceSubprocess
import me.rerere.workspace.WorkspaceSubprocessRequest
import me.rerere.workspace.WorkspaceTextSnapshot
import me.rerere.workspace.WorkspaceTextWriteGuard
import me.rerere.workspace.WorkspaceTextWriteResult
import me.rerere.workspace.WorkspaceTransferItemResult
import me.rerere.workspace.WorkspaceTransferMode
import me.rerere.workspace.WorkspaceTransferProgress
import me.rerere.workspace.WorkspaceTransferResult
import me.rerere.workspace.sandbox.SandboxWorkspaceBackend
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import kotlin.coroutines.coroutineContext

enum class WorkspaceBackendKind(val dbCode: Int) {
    LOCAL(0),
    SSH_DIRECT(1),
    SANDBOX(2);

    companion object {
        /** DB71 显式固定码反序列化；未知值 fail-closed 抛错，绝不静默落回 LOCAL */
        fun fromDbCode(code: Int): WorkspaceBackendKind = when (code) {
            LOCAL.dbCode -> LOCAL
            SSH_DIRECT.dbCode -> SSH_DIRECT
            SANDBOX.dbCode -> SANDBOX
            else -> throw IllegalArgumentException("Unknown workspace backend kind code: $code")
        }
    }
}

class RoutingWorkspaceBackend(
    private val local: LocalWorkspaceBackend,
    private val ssh: SshWorkspaceBackend,
    private val sandbox: SandboxWorkspaceBackend?,
    private val selector: (root: String) -> WorkspaceBackendKind,
) : WorkspaceBackend {
    constructor(
        local: LocalWorkspaceBackend,
        ssh: SshWorkspaceBackend,
        selector: (root: String) -> WorkspaceBackendKind,
    ) : this(local = local, ssh = ssh, sandbox = null, selector = selector)

    private fun backendFor(root: String): WorkspaceBackend = when (selector(root)) {
        WorkspaceBackendKind.LOCAL -> local
        WorkspaceBackendKind.SSH_DIRECT -> ssh
        WorkspaceBackendKind.SANDBOX -> requireSandboxBackend(root)
    }

    private fun requireSandboxBackend(root: String): SandboxWorkspaceBackend =
        sandbox ?: throw IllegalStateException("Cloud sandbox backend is not configured for workspace: $root")

    override fun ensureWorkspace(root: String) = backendFor(root).ensureWorkspace(root)
    override fun filesDir(root: String): File = backendFor(root).filesDir(root)
    override fun hasRootfs(root: String): Boolean = backendFor(root).hasRootfs(root)
    override fun rootfsEnvironment(root: String): RootfsEnvironment? = backendFor(root).rootfsEnvironment(root)
    override fun workspaceExists(root: String): Boolean = backendFor(root).workspaceExists(root)
    override fun deleteWorkspace(root: String): Boolean {
        ssh.evictConnection(root)
        sandbox?.evictSessionCache(root)
        return local.deleteWorkspace(root)
    }
    override fun cleanupAllTempDirs() = local.cleanupAllTempDirs()

    override fun listFiles(root: String, path: String, area: WorkspaceStorageArea): List<WorkspaceFileEntry> =
        backendFor(root).listFiles(root, path, area)

    override fun stat(root: String, path: String, area: WorkspaceStorageArea): WorkspacePathInfo =
        backendFor(root).stat(root, path, area)

    override fun readText(root: String, path: String): String =
        backendFor(root).readText(root, path)

    override fun readTextSnapshot(root: String, path: String, area: WorkspaceStorageArea): WorkspaceTextSnapshot =
        backendFor(root).readTextSnapshot(root, path, area)

    override fun checkFileChanged(
        root: String,
        path: String,
        expectedRevision: String,
        area: WorkspaceStorageArea,
    ): WorkspaceTextSnapshot? = backendFor(root).checkFileChanged(root, path, expectedRevision, area)

    override fun writeTextWithRevision(
        root: String,
        path: String,
        text: String,
        expectedRevision: String,
        guard: WorkspaceTextWriteGuard?,
    ): WorkspaceTextWriteResult = backendFor(root).writeTextWithRevision(root, path, text, expectedRevision, guard)

    override fun mkdir(root: String, path: String, area: WorkspaceStorageArea): WorkspaceFileEntry =
        backendFor(root).mkdir(root, path, area)

    override fun createFile(root: String, path: String, text: String): WorkspaceFileEntry =
        backendFor(root).createFile(root, path, text)

    override fun createDirectory(root: String, path: String): WorkspaceFileEntry =
        backendFor(root).createDirectory(root, path)

    override fun createDirectory(root: String, path: String, area: WorkspaceStorageArea): WorkspaceFileEntry =
        backendFor(root).createDirectory(root, path, area)

    override fun writeText(root: String, path: String, text: String, overwrite: Boolean): WorkspaceFileEntry =
        backendFor(root).writeText(root, path, text, overwrite)

    override fun importFile(
        root: String,
        destinationPath: String,
        area: WorkspaceStorageArea,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry = backendFor(root).importFile(root, destinationPath, area, fileName, inputStream)

    override suspend fun importFolder(
        root: String,
        destinationPath: String,
        area: WorkspaceStorageArea,
        treeRoot: WorkspaceImportNode,
    ): WorkspaceImportResult = backendFor(root).importFolder(root, destinationPath, area, treeRoot)

    override suspend fun exportArchive(
        root: String,
        paths: List<String>,
        area: WorkspaceStorageArea,
        outputStream: OutputStream,
    ): WorkspaceArchiveResult = backendFor(root).exportArchive(root, paths, area, outputStream)

    override suspend fun extractArchive(
        root: String,
        path: String,
        area: WorkspaceStorageArea,
        password: CharArray?,
        nameEncoding: String?,
        onProgress: (WorkspaceExtractProgress) -> Unit,
    ): WorkspaceExtractResult = backendFor(root).extractArchive(root, path, area, password, nameEncoding, onProgress)

    override fun fileSize(root: String, path: String, area: WorkspaceStorageArea): Long =
        backendFor(root).fileSize(root, path, area)

    override fun resolveLocalFile(root: String, path: String, area: WorkspaceStorageArea): File? =
        backendFor(root).resolveLocalFile(root, path, area)

    override fun exportFile(root: String, path: String, area: WorkspaceStorageArea, outputStream: OutputStream) =
        backendFor(root).exportFile(root, path, area, outputStream)

    override fun rootfsFileSize(root: String, path: String, mounts: WorkspaceMountSelection): Long =
        backendFor(root).rootfsFileSize(root, path, mounts)

    override fun exportRootfsFile(root: String, path: String, outputStream: OutputStream, mounts: WorkspaceMountSelection) =
        backendFor(root).exportRootfsFile(root, path, outputStream, mounts)

    override fun <T> readRootfsFileBounded(
        root: String, path: String, maxBytes: Long, mounts: WorkspaceMountSelection, read: (InputStream) -> T,
    ): T = backendFor(root).readRootfsFileBounded(root, path, maxBytes, mounts, read)

    override fun rootfsFileSha256OrNull(root: String, path: String, mounts: WorkspaceMountSelection): String? =
        backendFor(root).rootfsFileSha256OrNull(root, path, mounts)

    override fun rootfsStat(root: String, path: String, mounts: WorkspaceMountSelection): WorkspacePathInfo =
        backendFor(root).rootfsStat(root, path, mounts)

    override fun resolveRootfsFile(root: String, path: String, mounts: WorkspaceMountSelection): File? =
        backendFor(root).resolveRootfsFile(root, path, mounts)

    override fun listRootfs(root: String, path: String, mounts: WorkspaceMountSelection): List<WorkspaceFileEntry> =
        backendFor(root).listRootfs(root, path, mounts)

    override fun writeRootfsText(
        root: String,
        path: String,
        text: String,
        overwrite: Boolean,
        mounts: WorkspaceMountSelection,
        createMissingParents: Boolean,
    ): WorkspaceFileEntry = backendFor(root).writeRootfsText(root, path, text, overwrite, mounts, createMissingParents)

    override fun deleteRootfsFile(root: String, path: String, mounts: WorkspaceMountSelection): Boolean =
        backendFor(root).deleteRootfsFile(root, path, mounts)

    override fun deleteFile(root: String, path: String, recursive: Boolean, area: WorkspaceStorageArea): Boolean =
        backendFor(root).deleteFile(root, path, recursive, area)

    override suspend fun deleteFiles(
        root: String,
        paths: List<String>,
        area: WorkspaceStorageArea,
    ): WorkspaceDeleteResult = backendFor(root).deleteFiles(root, paths, area)

    override fun moveFile(root: String, source: String, target: String, overwrite: Boolean): WorkspaceFileEntry =
        backendFor(root).moveFile(root, source, target, overwrite)

    override fun copyFile(root: String, source: String, target: String): WorkspaceFileEntry =
        backendFor(root).copyFile(root, source, target)

    override suspend fun transferFiles(
        sourceRoot: String,
        paths: List<String>,
        targetRoot: String,
        targetDir: String,
        mode: WorkspaceTransferMode,
        onProgress: (WorkspaceTransferProgress) -> Unit,
    ): WorkspaceTransferResult = withContext(Dispatchers.IO) {
        coroutineContext.ensureActive()
        val srcKind = selector(sourceRoot)
        val dstKind = selector(targetRoot)
        if (srcKind == WorkspaceBackendKind.LOCAL && dstKind == WorkspaceBackendKind.LOCAL) {
            return@withContext local.transferFiles(sourceRoot, paths, targetRoot, targetDir, mode, onProgress)
        }
        if (srcKind == WorkspaceBackendKind.SSH_DIRECT && dstKind == WorkspaceBackendKind.SSH_DIRECT) {
            return@withContext ssh.transferFiles(sourceRoot, paths, targetRoot, targetDir, mode, onProgress)
        }
        if (srcKind == WorkspaceBackendKind.SANDBOX && dstKind == WorkspaceBackendKind.SANDBOX) {
            return@withContext requireSandboxBackend(sourceRoot).transferFiles(
                sourceRoot, paths, targetRoot, targetDir, mode, onProgress,
            )
        }
        val items = WorkspaceFileTransfer.dedupeSelection(paths).filter { it.isNotEmpty() }
        require(items.isNotEmpty()) { "Nothing selected" }
        val srcBackend = backendFor(sourceRoot)
        val dstBackend = backendFor(targetRoot)
        val stageDir = Files.createTempDirectory("rikki-xbackend-").toFile()
        try {
            val downloadErrors = HashMap<Int, Throwable>()
            val (hostRoot, hostPaths) = when (srcKind) {
                WorkspaceBackendKind.LOCAL -> local.filesDir(sourceRoot) to items
                WorkspaceBackendKind.SSH_DIRECT -> stageDir to items.mapIndexed { index, rel ->
                    coroutineContext.ensureActive()
                    val staged = "$index/${rel.substringAfterLast('/')}"
                    try {
                        ssh.downloadToHost(sourceRoot, rel, File(stageDir, staged))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        downloadErrors[index] = t
                    }
                    staged
                }
                WorkspaceBackendKind.SANDBOX -> stageDir to items.mapIndexed { index, rel ->
                    coroutineContext.ensureActive()
                    val staged = "$index/${rel.substringAfterLast('/')}"
                    try {
                        requireSandboxBackend(sourceRoot).downloadToHost(sourceRoot, rel, File(stageDir, staged))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        downloadErrors[index] = t
                    }
                    staged
                }
            }
            val readyIndices = items.indices.filter { it !in downloadErrors }
            // 若源端全部下载失败，直接返回错误而不触碰目标后端（防止触发云沙箱无谓懒创建）
            val importedByIndex = if (readyIndices.isEmpty()) {
                emptyMap()
            } else {
                val importedItems = dstBackend
                    .importFromHost(
                        hostRoot,
                        readyIndices.map { hostPaths[it] },
                        targetRoot,
                        WorkspaceStorageArea.FILES,
                        targetDir,
                        onProgress,
                    )
                    .items
                readyIndices.indices.associate { pos -> readyIndices[pos] to importedItems[pos] }
            }
            WorkspaceTransferResult(
                items.mapIndexed { index, rel ->
                    coroutineContext.ensureActive()
                    val error = downloadErrors[index]
                    val item = importedByIndex[index]
                    when {
                        error != null -> failedItem(rel, error)
                        item == null -> failedItem(rel, IllegalStateException("Missing transfer result"))
                        item.target == null -> item.copy(source = rel)
                        mode == WorkspaceTransferMode.MOVE -> try {
                            srcBackend.deleteFile(sourceRoot, rel, recursive = item.isDirectory, area = WorkspaceStorageArea.FILES)
                            item.copy(source = rel)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            failedItem(rel, t)
                        }
                        else -> item.copy(source = rel)
                    }
                },
            )
        } finally {
            stageDir.deleteRecursively()
        }
    }

    private fun failedItem(source: String, error: Throwable) = WorkspaceTransferItemResult(
        source = source,
        errorCode = (error as? WorkspaceFileOperationException)?.code ?: WorkspaceFileOperationException.FILE_IO_ERROR,
        error = error.message ?: error.javaClass.simpleName,
    )

    override suspend fun importFromHost(
        sourceRoot: File,
        paths: List<String>,
        root: String,
        area: WorkspaceStorageArea,
        targetDir: String,
        onProgress: (WorkspaceTransferProgress) -> Unit,
    ): WorkspaceTransferResult = backendFor(root).importFromHost(sourceRoot, paths, root, area, targetDir, onProgress)

    override suspend fun importFolderFromHost(
        sourceDir: File,
        name: String,
        root: String,
        area: WorkspaceStorageArea,
        targetDir: String,
        onProgress: (WorkspaceTransferProgress) -> Unit,
    ): WorkspaceTransferItemResult = backendFor(root).importFolderFromHost(sourceDir, name, root, area, targetDir, onProgress)

    override fun glob(root: String, pattern: String, path: String): List<WorkspaceFileEntry> =
        backendFor(root).glob(root, pattern, path)

    override fun grep(
        root: String,
        query: String,
        path: String,
        regex: Boolean,
        ignoreCase: Boolean,
        includeGlob: String?,
    ): List<WorkspaceSearchMatch> = backendFor(root).grep(root, query, path, regex, ignoreCase, includeGlob)

    override fun executeCommand(
        root: String,
        command: String,
        cwd: String,
        timeoutMillis: Long,
        stdin: ByteArray?,
        mounts: WorkspaceMountSelection,
        shellCompatibilityMode: Boolean,
    ): WorkspaceCommandResult = backendFor(root).executeCommand(root, command, cwd, timeoutMillis, stdin, mounts, shellCompatibilityMode)

    override fun installRootfs(root: String, url: String, onProgress: (RootfsInstallProgress) -> Unit) =
        backendFor(root).installRootfs(root, url, onProgress)

    override fun openShell(root: String, request: WorkspaceShellRequest): WorkspacePty =
        backendFor(root).openShell(root, request)

    override fun openSubprocess(root: String, request: WorkspaceSubprocessRequest): WorkspaceSubprocess =
        backendFor(root).openSubprocess(root, request)

    override fun supportsPersistentPosixShell(root: String): Boolean =
        backendFor(root).supportsPersistentPosixShell(root)

    override fun nonPosixRemoteShellLabel(root: String): String? =
        backendFor(root).nonPosixRemoteShellLabel(root)
}
