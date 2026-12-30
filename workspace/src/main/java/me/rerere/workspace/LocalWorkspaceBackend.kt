package me.rerere.workspace

import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * The workspace runtime: PRoot, rootfs installation, interactive PTYs and file
 * operations on app-private storage. Device directories are re-validated against
 * primary shared storage on every use.
 */
class LocalWorkspaceBackend(
    private val manager: WorkspaceManager,
    private val installer: RootfsInstaller,
    private val nativeLibraryDir: File,
    private val deviceGuard: WorkspaceDeviceDirectoryGuard?,
    private val patcher: RootfsPatcher = RootfsPatcher(),
    /**
     * Note file bound at `/device/<alias>` for unavailable device directories (null = not bound).
     * A file, not a directory: anything written below the alias fails with ENOTDIR instead of
     * landing in the rootfs (PRoot's fake root would bypass a read-only directory we own).
     */
    private val unavailableDeviceNote: File? = null,
) : WorkspaceBackend {

    override fun ensureWorkspace(root: String) { manager.ensureWorkspace(root) }
    override fun filesDir(root: String): File = manager.filesDir(root)
    override fun hasRootfs(root: String): Boolean = manager.hasRootfs(root)
    override fun rootfsEnvironment(root: String): RootfsEnvironment? = manager.rootfsEnvironment(root)
    override fun workspaceExists(root: String): Boolean = manager.filesDir(root).isDirectory
    override fun deleteWorkspace(root: String): Boolean = manager.deleteWorkspace(root)
    override fun cleanupAllTempDirs() = manager.cleanupAllTempDirs()

    override fun listFiles(root: String, path: String, area: WorkspaceStorageArea) = manager.listFiles(root, path, area)
    override fun stat(root: String, path: String, area: WorkspaceStorageArea) = manager.stat(root, path, area)
    override fun readText(root: String, path: String) = manager.readText(root, path)
    override fun readTextSnapshot(root: String, path: String, area: WorkspaceStorageArea) = manager.readTextSnapshot(root, path, area)
    override fun writeTextWithRevision(
        root: String,
        path: String,
        text: String,
        expectedRevision: String,
        guard: WorkspaceTextWriteGuard?,
    ) =
        manager.writeTextWithRevision(root, path, text, expectedRevision, guard)
    override fun mkdir(root: String, path: String, area: WorkspaceStorageArea) = manager.mkdir(root, path, area)
    override fun createFile(root: String, path: String, text: String) = manager.createFile(root, path, text)
    override fun createDirectory(root: String, path: String) = manager.createDirectory(root, path)
    override fun createDirectory(root: String, path: String, area: WorkspaceStorageArea) =
        manager.createDirectory(root, path, area)
    override fun writeText(root: String, path: String, text: String, overwrite: Boolean) =
        manager.writeText(root, path, text, overwrite)
    override fun importFile(root: String, destinationPath: String, area: WorkspaceStorageArea, fileName: String, inputStream: InputStream) =
        manager.importFile(root, destinationPath, area, fileName, inputStream)
    override suspend fun importFolder(root: String, destinationPath: String, area: WorkspaceStorageArea, treeRoot: WorkspaceImportNode) =
        manager.importFolder(root, destinationPath, area, treeRoot)
    override suspend fun exportArchive(root: String, paths: List<String>, area: WorkspaceStorageArea, outputStream: OutputStream) =
        manager.exportArchive(root, paths, area, outputStream)
    override suspend fun extractArchive(
        root: String,
        path: String,
        area: WorkspaceStorageArea,
        password: CharArray?,
        nameEncoding: String?,
        onProgress: (WorkspaceExtractProgress) -> Unit,
    ) = manager.extractArchive(root, path, area, password, nameEncoding, onProgress)
    override fun fileSize(root: String, path: String, area: WorkspaceStorageArea) = manager.fileSize(root, path, area)
    override fun resolveLocalFile(root: String, path: String, area: WorkspaceStorageArea): File? =
        runCatching { manager.resolveFile(root, path, area) }.getOrNull()
    override fun exportFile(root: String, path: String, area: WorkspaceStorageArea, outputStream: OutputStream) =
        manager.exportFile(root, path, area, outputStream)

    private fun bindMounts(mounts: WorkspaceMountSelection): List<WorkspaceBindMount> =
        manager.agentBindMounts(mounts.exposedTargets) + deviceMounts(mounts).map { it.toBindMount() }

    /**
     * True only when [cleanGuestPath] targets an actually bound non-device agent mount in the
     * 3-way intersection `mounts.exposedTargets ∩ allowedTargets ∩ manager.agentBindMounts(...)`.
     */
    internal fun hasBoundAgentMount(
        cleanGuestPath: String,
        mounts: WorkspaceMountSelection,
        allowedTargets: Set<String>,
    ): Boolean {
        val effectiveTargets = mounts.exposedTargets intersect allowedTargets
        if (effectiveTargets.isEmpty()) return false
        return manager.agentBindMounts(effectiveTargets).any { mount ->
            cleanGuestPath == mount.target || cleanGuestPath.startsWith("${mount.target}/")
        }
    }

    private fun deviceMounts(mounts: WorkspaceMountSelection): List<WorkspaceDeviceMount> {
        if (mounts.deviceMounts.isEmpty() && mounts.unavailableDeviceAliases.isEmpty()) return emptyList()
        val unavailable = mounts.unavailableDeviceAliases.toMutableList()
        val resolved = mounts.deviceMounts.mapNotNull { spec ->
            val source = deviceGuard?.let { guard -> runCatching { guard.resolveSource(spec.sourcePath) }.getOrNull() }
            if (source == null) {
                unavailable += spec.alias
                null
            } else {
                WorkspaceDeviceMount(spec.id, spec.alias, source)
            }
        }
        deviceGuard?.validateConnections(resolved)
        val placeholder = unavailableDeviceNote?.takeIf { unavailable.isNotEmpty() }?.let(::ensureUnavailableNote)
            ?: return resolved
        return resolved + unavailable.distinct()
            .filter { alias -> resolved.none { it.alias == alias } }
            .map { alias -> WorkspaceDeviceMount("unavailable:$alias", alias, placeholder) }
    }

    override fun rootfsFileSize(root: String, path: String, mounts: WorkspaceMountSelection) =
        manager.rootfsFileSize(root, path, bindMounts(mounts), mounts.filesScope, mounts.allowSystemRootfs)
    override fun exportRootfsFile(root: String, path: String, outputStream: OutputStream, mounts: WorkspaceMountSelection) =
        manager.exportRootfsFile(root, path, outputStream, bindMounts(mounts), mounts.filesScope, mounts.allowSystemRootfs)
    override fun <T> readRootfsFileBounded(
        root: String, path: String, maxBytes: Long, mounts: WorkspaceMountSelection, read: (InputStream) -> T,
    ): T = manager.openRootfsFileBounded(
        root, path, maxBytes, bindMounts(mounts), mounts.filesScope, mounts.allowSystemRootfs,
    ).use(read)
    override fun rootfsStat(root: String, path: String, mounts: WorkspaceMountSelection) =
        manager.rootfsStat(root, path, bindMounts(mounts), mounts.filesScope, mounts.allowSystemRootfs)
    override fun resolveRootfsFile(root: String, path: String, mounts: WorkspaceMountSelection) =
        manager.resolveRootfsFile(root, path, bindMounts(mounts), mounts.filesScope, mounts.allowSystemRootfs)
    override fun listRootfs(root: String, path: String, mounts: WorkspaceMountSelection) =
        manager.listRootfs(root, path, bindMounts(mounts), mounts.filesScope, mounts.allowSystemRootfs)
    override fun writeRootfsText(
        root: String,
        path: String,
        text: String,
        overwrite: Boolean,
        mounts: WorkspaceMountSelection,
        createMissingParents: Boolean,
    ) = manager.writeRootfsText(
        root = root,
        path = path,
        text = text,
        overwrite = overwrite,
        mounts = bindMounts(mounts),
        filesScope = mounts.filesScope,
        allowSystemRootfs = mounts.allowSystemRootfs,
        createMissingParents = createMissingParents,
    )
    override fun deleteRootfsFile(root: String, path: String, mounts: WorkspaceMountSelection): Boolean =
        manager.deleteRootfsFile(root, path, bindMounts(mounts), mounts.filesScope, mounts.allowSystemRootfs)

    override fun deleteFile(root: String, path: String, recursive: Boolean, area: WorkspaceStorageArea) =
        manager.deleteFile(root, path, recursive, area)
    override suspend fun deleteFiles(root: String, paths: List<String>, area: WorkspaceStorageArea) =
        manager.deleteFiles(root, paths, area)
    override fun moveFile(root: String, source: String, target: String, overwrite: Boolean) =
        manager.moveFile(root, source, target, overwrite)
    override fun copyFile(root: String, source: String, target: String) = manager.copyFile(root, source, target)
    override suspend fun transferFiles(
        sourceRoot: String,
        paths: List<String>,
        targetRoot: String,
        targetDir: String,
        mode: WorkspaceTransferMode,
        onProgress: (WorkspaceTransferProgress) -> Unit,
    ) = manager.transferFiles(sourceRoot, paths, targetRoot, targetDir, mode, onProgress)
    override suspend fun importFromHost(
        sourceRoot: File,
        paths: List<String>,
        root: String,
        area: WorkspaceStorageArea,
        targetDir: String,
        onProgress: (WorkspaceTransferProgress) -> Unit,
    ) = manager.importFromHost(sourceRoot, paths, root, area, targetDir, onProgress)
    override suspend fun importFolderFromHost(
        sourceDir: File,
        name: String,
        root: String,
        area: WorkspaceStorageArea,
        targetDir: String,
        onProgress: (WorkspaceTransferProgress) -> Unit,
    ) = manager.importFolderFromHost(sourceDir, name, root, area, targetDir, onProgress)
    override fun glob(root: String, pattern: String, path: String) = manager.glob(root, pattern, path)
    override fun grep(root: String, query: String, path: String, regex: Boolean, ignoreCase: Boolean, includeGlob: String?) =
        manager.grep(root, query, path, regex, ignoreCase, includeGlob)

    override fun executeCommand(
        root: String, command: String, cwd: String, timeoutMillis: Long, stdin: ByteArray?,
        mounts: WorkspaceMountSelection, shellCompatibilityMode: Boolean,
    ): WorkspaceCommandResult = manager.executeCommand(
        root = root, command = command, cwd = cwd, timeoutMillis = timeoutMillis, stdin = stdin,
        exposedTargets = mounts.exposedTargets, shellCompatibilityMode = shellCompatibilityMode,
        deviceMounts = deviceMounts(mounts), filesScope = mounts.filesScope,
    )

    override fun installRootfs(root: String, url: String, onProgress: (RootfsInstallProgress) -> Unit) =
        installer.install(root, url, onProgress)

    override fun openShell(root: String, request: WorkspaceShellRequest): WorkspacePty {
        manager.ensureWorkspace(root)
        val runtimeMounts = manager.buildRuntimeBindMounts(
            root = root,
            exposedTargets = request.mounts.exposedTargets,
            deviceMounts = deviceMounts(request.mounts),
        )
        val histFile = when {
            request.disableHistory -> "/dev/null"
            manager.isSharedRuntime(root) -> WorkspaceManager.SHARED_HISTFILE
            else -> null
        }
        return WorkspaceInteractiveShell.start(
            nativeLibraryDir = nativeLibraryDir,
            filesDir = manager.filesDir(root),
            linuxDir = manager.linuxDir(root),
            tempDir = manager.tempDir(root),
            bindMounts = runtimeMounts,
            rows = request.rows.coerceIn(1, 500),
            columns = request.columns.coerceIn(1, 1000),
            extraEnv = request.extraEnv,
            patcher = patcher,
            patchOptions = RootfsPatchOptions(nameservers = request.patchOptions.nameservers.take(8)),
            shellCompatibilityMode = request.shellCompatibilityMode,
            filesScope = request.mounts.filesScope,
            histFile = histFile,
        )
    }

    override fun openSubprocess(root: String, request: WorkspaceSubprocessRequest): WorkspaceSubprocess {
        if (!request.isolatedEmptyWorkspace && request.explicitWorkspaceDir == null) {
            manager.ensureWorkspace(root)
        }
        val runtimeMounts = manager.buildRuntimeBindMounts(
            root = root,
            exposedTargets = request.mounts.exposedTargets,
            deviceMounts = deviceMounts(request.mounts),
        )
        return WorkspaceSubprocess.start(
            nativeLibraryDir = nativeLibraryDir,
            filesDir = manager.filesDir(root),
            linuxDir = manager.linuxDir(root),
            tempDir = manager.tempDir(root),
            bindMounts = runtimeMounts,
            request = request,
            patcher = patcher,
        )
    }

    private companion object {
        const val UNAVAILABLE_TEXT =
            "This device directory is currently unavailable: all-files access is not granted " +
                "or the connected folder no longer exists.\n" +
                "Fix it in RikkiHub > Workspace > Device directories.\n"

        fun ensureUnavailableNote(note: File): File {
            synchronized(this) {
                if (!note.isFile || note.readText() != UNAVAILABLE_TEXT) {
                    note.parentFile?.mkdirs()
                    note.delete()
                    note.writeText(UNAVAILABLE_TEXT)
                }
            }
            return note
        }
    }
}
