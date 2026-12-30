package me.rerere.workspace

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption

class WorkspaceManager(
    private val baseDir: File,
    private val config: WorkspaceConfig = WorkspaceConfig(),
    private val shellRunner: WorkspaceShellRunner = HostShellRunner(),
    val bindMounts: List<WorkspaceBindMount> = emptyList(),
    private val linuxDirResolver: ((root: String) -> File)? = null,
    private val isSharedRuntimeResolver: (root: String) -> Boolean = { false },
    private val sharedLinuxDirProvider: (() -> File?)? = null,
) {
    private val fileSystem = WorkspaceFileSystem(config)
    private val treeImporter = WorkspaceTreeImporter(fileSystem)
    private val archiveExporter = WorkspaceArchiveExporter(fileSystem)
    private val archiveExtractor = WorkspaceArchiveExtractor(fileSystem)
    private val batchDeleter = WorkspaceBatchDeleter(fileSystem)
    internal val fileTransfer = WorkspaceFileTransfer(fileSystem)

    fun agentBindMounts(exposedTargets: Set<String>): List<WorkspaceBindMount> =
        bindMounts.filter { mount ->
            val target = mount.target.trimEnd('/')
            when (target) {
                // One existing exposeSkills switch controls BOTH physical trees. A standalone
                // builtin target cannot bypass a disabled /skills exposure (including harness).
                "/skills", "/builtin_skills" -> "/skills" in exposedTargets
                else -> target !in OPTIONAL_AGENT_MOUNT_TARGETS || target in exposedTargets
            }
        }.also { mounts ->
            mounts.filter { it.target.trimEnd('/') == "/builtin_skills" }.forEach { mount ->
                require(mount.source.canonicalFile == mount.source.absoluteFile.normalize() && mount.source.isDirectory) {
                    "Builtin skill mount source is unavailable or unsafe"
                }
            }
        }

    private fun sortedBindMounts(mounts: List<WorkspaceBindMount> = bindMounts): List<WorkspaceBindMount> =
        mounts.sortedByDescending { it.target.trimEnd('/').length }

    init {
        baseDir.mkdirs()
    }

    fun ensureWorkspace(root: String): File {
        val dir = workspaceDir(root)
        filesDir(root).mkdirs()
        if (!isSharedRuntime(root)) {
            File(dir, LINUX_DIR).mkdirs()
        }
        tempDir(root).mkdirs()
        return dir
    }

    fun workspaceDir(root: String): File {
        requireValidRoot(root)
        return File(baseDir, root)
    }

    fun filesDir(root: String): File = File(workspaceDir(root), FILES_DIR)

    fun linuxDir(root: String): File = linuxDirResolver?.invoke(root) ?: File(workspaceDir(root), LINUX_DIR)

    fun privateLinuxDir(root: String): File = File(workspaceDir(root), LINUX_DIR)

    fun isSharedRuntime(root: String): Boolean = isSharedRuntimeResolver(root)

    fun tempDir(root: String): File = File(workspaceDir(root), TEMP_DIR)

    fun shellStateDir(root: String): File = File(workspaceDir(root), SHELL_STATE_DIR)

    fun hasRootfs(root: String): Boolean = isUsableRootfs(linuxDir(root))

    /** Rootfs 内执行命令实际使用的 shell（/bin/bash 或 /bin/sh） */
    fun rootfsShell(root: String): String = rootfsShell(linuxDir(root))

    /** Rootfs 的 shell 与发行版；rootfs 未安装时为 null */
    fun rootfsEnvironment(root: String): RootfsEnvironment? =
        linuxDir(root).takeIf(::isUsableRootfs)?.let(::readRootfsEnvironment)

    /** Single source of truth for PRoot runtime bind mounts across executeCommand, openShell, and openSubprocess. */
    fun buildRuntimeBindMounts(
        root: String,
        exposedTargets: Set<String> = OPTIONAL_AGENT_MOUNT_TARGETS,
        deviceMounts: List<WorkspaceDeviceMount> = emptyList(),
        extraBinds: List<WorkspaceBindMount> = emptyList(),
    ): List<WorkspaceBindMount> = buildList {
        addAll(agentBindMounts(exposedTargets))
        addAll(deviceMounts.map { it.toBindMount() })
        if (isSharedRuntime(root)) {
            addAll(perWorkspaceIsolationBinds(tempDir(root), shellStateDir(root)))
        }
        addAll(extraBinds)
    }.distinct()

    fun deleteWorkspace(root: String): Boolean = WorkspaceFileMutations.withLocks(
        listOf(filesDir(root), privateLinuxDir(root), tempDir(root)),
    ) { WorkspaceSafeDelete.deleteTreeNoFollow(workspaceDir(root)) }

    /**
     * Ensures `workspaces/<root>` exists as a real (non-symlink) `0700` directory under the verified
     * real `baseDir`, without creating `linux/` or following symlinks. Must only be invoked for a
     * live, gate-verified local workspace (never after `closeWorkspace` or during cleanup).
     */
    fun ensureWorkspaceParentDirNoFollow(root: String) {
        requireValidRoot(root)
        val basePath = baseDir.toPath()
        if (!Files.exists(basePath, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(basePath)
        }
        require(!Files.isSymbolicLink(basePath) && Files.isDirectory(basePath, LinkOption.NOFOLLOW_LINKS)) {
            "Workspaces base directory is unavailable or a symbolic link"
        }
        val ops = selectRootfsFsOps()
        val canonicalBase = baseDir.canonicalFile
        val rootSeg = RawSegment.fromUtf8(root)
        ops.openRootDir(canonicalBase).use { wsBase ->
            val existing = ops.statAtNoFollow(wsBase, rootSeg)
            if (existing == null) {
                try {
                    ops.mkdirAt(wsBase, rootSeg, PosixMode.OWNER_RWX)
                } catch (e: PosixIoException) {
                    if (e.errno != PosixErrno.EEXIST) throw e
                }
            }
            val verified = ops.statAtNoFollow(wsBase, rootSeg)
                ?: throw IOException("Workspace directory missing after creation")
            require(!verified.isSymlink && verified.isDir) {
                "Workspace directory is unavailable or a symbolic link"
            }
        }
    }

    /**
     * Lossless clone of [sharedLinuxDir] into an exclusive `linux.staging.<rand>` directory beside
     * `workspaces/<root>/linux` (Section 2 & 3.2 of `设计-13共享克隆修复.md`).
     *
     * Holds `WorkspaceFileMutations.withSuspendingLocks(shared, privateLinux)` then
     * `RootfsPatcher.withPatchLock(shared)`. Uses cooperative coroutine cancellation without
     * `runInterruptible` and preserves/restores any external thread interrupt flag outside cleanup.
     */
    suspend fun cloneSharedRootfs(
        sharedLinuxDir: File,
        runtimeBaseDir: File,
        root: String,
        skipRelativePrefixes: Set<String> = WorkspaceSafeDelete.DEFAULT_CLONE_EXCLUDES,
        onEntry: ((Int) -> Unit)? = null,
    ): ClonedStagingResult {
        requireValidRoot(root)
        val sharedPath = sharedLinuxDir.toPath()
        require(!Files.isSymbolicLink(sharedPath) && Files.isDirectory(sharedPath, LinkOption.NOFOLLOW_LINKS)) {
            "Shared rootfs directory is unavailable or a symbolic link"
        }
        val wsDir = workspaceDir(root)
        val wsDirPath = wsDir.toPath()
        require(!Files.isSymbolicLink(wsDirPath) && Files.isDirectory(wsDirPath, LinkOption.NOFOLLOW_LINKS)) {
            "Workspace directory is unavailable or a symbolic link"
        }
        val privLinux = privateLinuxDir(root)
        if (Files.isSymbolicLink(privLinux.toPath())) {
            throw OrphanIsolatedDirConflictException(
                "已有独立环境残留，已保留。请先备份，确认不再需要后再清理残留。",
                PrivateLinuxConflictReason.SYMLINK,
            )
        }
        val cloneContext = currentCoroutineContext()
        return WorkspaceFileMutations.withSuspendingLocks(listOf(sharedLinuxDir, privLinux)) {
            cloneContext.ensureActive()
            RootfsPatcher.withPatchLock(sharedLinuxDir) {
                val externalInterrupt = Thread.interrupted()
                try {
                    RootfsCloneEngine(selectRootfsFsOps()).cloneIntoExclusiveStaging(
                        runtimeBaseDir = runtimeBaseDir,
                        sharedName = sharedLinuxDir.name,
                        workspacesBaseDir = baseDir,
                        workspaceRootName = root,
                        skipRelativePrefixes = skipRelativePrefixes,
                        checkCancelled = { cloneContext.ensureActive() },
                        onEntry = onEntry,
                    )
                } finally {
                    if (externalInterrupt) {
                        Thread.currentThread().interrupt()
                    }
                }
            }
        }
    }

    /** Probes `workspaces/<root>/linux` from the verified real parent without modifying permissions or following symlinks. */
    fun probePrivateLinuxDir(root: String): PrivateLinuxProbeResult {
        requireValidRoot(root)
        return probePrivateLinuxDirNoModify(baseDir, root)
    }

    fun verifyStagingIdentity(root: String, stagingName: String, expectedIdentity: NodeIdentity): Boolean {
        requireValidRoot(root)
        val ops = selectRootfsFsOps()
        val canonicalBase = runCatching { baseDir.canonicalFile }.getOrNull() ?: return false
        return runCatching {
            ops.openRootDir(canonicalBase).use { wsBase ->
                val wsStat = ops.statAtNoFollow(wsBase, RawSegment.fromUtf8(root)) ?: return@use false
                if (!wsStat.isDir) return@use false
                ops.openDirNoFollow(wsBase, RawSegment.fromUtf8(root)).use { wsDir ->
                    val st = ops.statAtNoFollow(wsDir, RawSegment.fromUtf8(stagingName)) ?: return@use false
                    st.isDir && st.identity == expectedIdentity
                }
            }
        }.getOrDefault(false)
    }

    /** Same-parent `renameat(staging -> linux)` after verifying staging identity; kernel rejects replacing non-empty dir. */
    fun publishClonedStaging(root: String, stagingName: String, expectedStagingIdentity: NodeIdentity) {
        requireValidRoot(root)
        val ops = selectRootfsFsOps()
        val canonicalBase = baseDir.canonicalFile
        ops.openRootDir(canonicalBase).use { wsBase ->
            val wsStat = ops.statAtNoFollow(wsBase, RawSegment.fromUtf8(root))
                ?: throw RootfsCloneException("工作区目录不存在，无法发布独立环境")
            if (!wsStat.isDir) throw RootfsCloneException("工作区目录类型异常，无法发布独立环境")
            ops.openDirNoFollow(wsBase, RawSegment.fromUtf8(root)).use { wsDir ->
                val stagingSeg = RawSegment.fromUtf8(stagingName)
                val linuxSeg = RawSegment.fromUtf8(LINUX_DIR)
                val st = ops.statAtNoFollow(wsDir, stagingSeg)
                    ?: throw RootfsCloneException("暂存目录已消失，无法发布独立环境")
                if (!st.isDir || st.identity != expectedStagingIdentity) {
                    throw RootfsCloneException("暂存目录身份已变化，已中止发布")
                }
                try {
                    ops.renameAt(wsDir, stagingSeg, wsDir, linuxSeg)
                } catch (e: PosixIoException) {
                    if (e.errno == PosixErrno.ENOTEMPTY || e.errno == PosixErrno.EEXIST || e.errno == PosixErrno.ENOTDIR) {
                        throw OrphanIsolatedDirConflictException(
                            "已有独立环境残留，已保留。请先备份，确认不再需要后再清理残留。",
                            PrivateLinuxConflictReason.NON_EMPTY_DIR,
                        )
                    }
                    throw RootfsCloneException("发布独立环境改名失败: errno=${e.errno}", cause = e)
                }
            }
        }
    }

    /** Moves published `linux` back to [stagingName] iff it still matches [expectedIdentity], optionally restoring an empty `linux` dir. */
    fun rollbackPublishedLinux(
        root: String,
        stagingName: String,
        expectedIdentity: NodeIdentity,
        restoreEmptyDirMode: Int?,
    ): Boolean {
        requireValidRoot(root)
        val ops = selectRootfsFsOps()
        val canonicalBase = runCatching { baseDir.canonicalFile }.getOrNull() ?: return false
        return runCatching {
            ops.openRootDir(canonicalBase).use { wsBase ->
                val wsStat = ops.statAtNoFollow(wsBase, RawSegment.fromUtf8(root)) ?: return@use false
                if (!wsStat.isDir) return@use false
                ops.openDirNoFollow(wsBase, RawSegment.fromUtf8(root)).use { wsDir ->
                    val linuxSeg = RawSegment.fromUtf8(LINUX_DIR)
                    val stagingSeg = RawSegment.fromUtf8(stagingName)
                    val cur = ops.statAtNoFollow(wsDir, linuxSeg) ?: return@use false
                    if (!cur.isDir || cur.identity != expectedIdentity) return@use false
                    ops.renameAt(wsDir, linuxSeg, wsDir, stagingSeg)
                    if (restoreEmptyDirMode != null) {
                        runCatching {
                            ops.mkdirAt(wsDir, linuxSeg, PosixMode.OWNER_RWX)
                            ops.openDirNoFollow(wsDir, linuxSeg).use { emptyDir ->
                                ops.fchmodDir(emptyDir, restoreEmptyDirMode)
                            }
                        }
                    }
                    true
                }
            }
        }.getOrDefault(false)
    }

    /** Deletes [stagingName] inside `workspaces/<root>` iff it matches [expectedIdentity]; absent workspace/staging returns true without mkdirs. */
    fun deleteStagingIfMatches(root: String, stagingName: String, expectedIdentity: NodeIdentity): Boolean {
        requireValidRoot(root)
        val ops = selectRootfsFsOps()
        val canonicalBase = runCatching { baseDir.canonicalFile }.getOrNull() ?: return true
        if (!Files.exists(canonicalBase.toPath(), LinkOption.NOFOLLOW_LINKS)) return true
        return runCatching {
            ops.openRootDir(canonicalBase).use { wsBase ->
                val wsStat = ops.statAtNoFollow(wsBase, RawSegment.fromUtf8(root)) ?: return@use true
                if (!wsStat.isDir) return@use false
                ops.openDirNoFollow(wsBase, RawSegment.fromUtf8(root)).use { wsDir ->
                    deleteChildMatchingIdentity(ops, wsDir, RawSegment.fromUtf8(stagingName), expectedIdentity)
                }
            }
        }.getOrDefault(false)
    }

    /**
     * Cleans an orphaned `workspaces/<root>/linux` entry under the `filesDir` write lock (matching
     * [deleteWorkspace] without resolving a potentially symlinked `linux`). Symlinks are unlinked
     * directly; files/directories are atomically renamed to a unique `linux.trash.<rand>` before deletion
     * with NO fallback deletion of the fixed `linux` path on rename failure.
     */
    suspend fun cleanOrphanPrivateLinux(root: String, onDisplaced: () -> Unit): Long {
        requireValidRoot(root)
        return WorkspaceFileMutations.withSuspendingLock(filesDir(root)) {
            val ops = selectRootfsFsOps()
            val canonicalBase = baseDir.canonicalFile
            if (!Files.exists(canonicalBase.toPath(), LinkOption.NOFOLLOW_LINKS)) return@withSuspendingLock 0L
            ops.openRootDir(canonicalBase).use { wsBase ->
                val wsSeg = RawSegment.fromUtf8(root)
                val wsStat = ops.statAtNoFollow(wsBase, wsSeg) ?: return@withSuspendingLock 0L
                if (!wsStat.isDir) throw IOException("工作区目录类型异常，无法清理残留")
                ops.openDirNoFollow(wsBase, wsSeg).use { wsDir ->
                    val linuxSeg = RawSegment.fromUtf8(LINUX_DIR)
                    val linuxStat = ops.statAtNoFollow(wsDir, linuxSeg) ?: return@withSuspendingLock 0L
                    if (linuxStat.isSymlink) {
                        ops.unlinkAt(wsDir, linuxSeg, removeDir = false)
                        ProotShellRunner.invalidatePatchedLinuxDir(privateLinuxDir(root))
                        onDisplaced()
                        return@withSuspendingLock 0L
                    }
                    val verifiedSize = when {
                        linuxStat.isRegularFile -> linuxStat.size
                        linuxStat.isDir -> WorkspaceSafeDelete.directorySizeBytesNoFollow(privateLinuxDir(root))
                        else -> 0L
                    }
                    var trashSeg: RawSegment? = null
                    repeat(5) {
                        val candidate = RawSegment.fromUtf8("linux.trash.${CloneJournalCodec.randomHex(12)}")
                        if (ops.statAtNoFollow(wsDir, candidate) == null) {
                            trashSeg = candidate
                            return@repeat
                        }
                    }
                    val chosenTrash = trashSeg ?: throw IOException("无法生成唯一的残留清理临时名")
                    currentCoroutineContext().ensureActive()
                    withContext(NonCancellable) {
                        ops.renameAt(wsDir, linuxSeg, wsDir, chosenTrash)
                        ProotShellRunner.invalidatePatchedLinuxDir(privateLinuxDir(root))
                        onDisplaced()
                        val deleted = deleteEntryNoFollow(ops, wsDir, chosenTrash)
                        if (!deleted) {
                            throw IOException("残留独立目录已移出但清理未完成，将在下次启动时继续删除")
                        }
                        verifiedSize
                    }
                }
            }
        }
    }

    data class SweepCandidate(val name: String, val identity: NodeIdentity)
    data class WorkspaceSweepSnapshot(val workspaceIdentity: NodeIdentity, val candidates: List<SweepCandidate>)

    fun listWorkspaceRootNamesNoFollow(): List<String> {
        val canonicalBase = runCatching { baseDir.canonicalFile }.getOrNull() ?: return emptyList()
        if (!Files.isDirectory(canonicalBase.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptyList()
        val ops = selectRootfsFsOps()
        val names = ArrayList<String>()
        runCatching {
            ops.openRootDir(canonicalBase).use { wsBase ->
                ops.openDirCursor(wsBase).use { cursor ->
                    while (true) {
                        val batch = cursor.nextBatch(128)
                        if (batch.isEmpty()) break
                        for (seg in batch) {
                            val name = seg.utf8Display()
                            if (name.endsWith(".remote") || !name.matches(ROOT_NAME_REGEX) || name == "." || name == "..") {
                                continue
                            }
                            val st = ops.statAtNoFollow(wsBase, seg) ?: continue
                            if (st.isDir) names += name
                        }
                    }
                }
            }
        }
        return names
    }

    fun snapshotWorkspaceSweepCandidates(root: String): WorkspaceSweepSnapshot? {
        if (!root.matches(ROOT_NAME_REGEX) || root == "." || root == "..") return null
        val canonicalBase = runCatching { baseDir.canonicalFile }.getOrNull() ?: return null
        val ops = selectRootfsFsOps()
        return runCatching {
            ops.openRootDir(canonicalBase).use { wsBase ->
                val wsSeg = RawSegment.fromUtf8(root)
                val wsStat = ops.statAtNoFollow(wsBase, wsSeg) ?: return@use null
                if (!wsStat.isDir) return@use null
                val candidates = ArrayList<SweepCandidate>()
                ops.openDirNoFollow(wsBase, wsSeg).use { wsDir ->
                    ops.openDirCursor(wsDir).use { cursor ->
                        while (true) {
                            val batch = cursor.nextBatch(128)
                            if (batch.isEmpty()) break
                            for (seg in batch) {
                                val name = seg.utf8Display()
                                if (!name.startsWith("linux.trash.") && !name.startsWith("linux.staging.")) continue
                                val st = ops.statAtNoFollow(wsDir, seg) ?: continue
                                candidates += SweepCandidate(name, st.identity)
                            }
                        }
                    }
                }
                WorkspaceSweepSnapshot(wsStat.identity, candidates)
            }
        }.getOrNull()
    }

    suspend fun deleteSweepCandidateVerified(
        root: String,
        workspaceIdentity: NodeIdentity,
        candidate: SweepCandidate,
        acquireWriteLock: Boolean,
    ): Boolean {
        if (!root.matches(ROOT_NAME_REGEX) || root == "." || root == "..") return false
        val action: () -> Boolean = {
            val canonicalBase = runCatching { baseDir.canonicalFile }.getOrNull()
            if (canonicalBase == null) {
                false
            } else {
                val ops = selectRootfsFsOps()
                runCatching {
                    ops.openRootDir(canonicalBase).use { wsBase ->
                        val wsSeg = RawSegment.fromUtf8(root)
                        val wsStat = ops.statAtNoFollow(wsBase, wsSeg) ?: return@use false
                        if (!wsStat.isDir || wsStat.identity != workspaceIdentity) return@use false
                        ops.openDirNoFollow(wsBase, wsSeg).use { wsDir ->
                            deleteChildMatchingIdentity(ops, wsDir, RawSegment.fromUtf8(candidate.name), candidate.identity)
                        }
                    }
                }.getOrDefault(false)
            }
        }
        return if (acquireWriteLock) {
            WorkspaceFileMutations.withSuspendingLock(filesDir(root)) { action() }
        } else {
            action()
        }
    }

    fun listFiles(
        root: String,
        path: String = "",
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): List<WorkspaceFileEntry> =
        fileSystem.list(areaDir(root, area), path)

    fun stat(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): WorkspacePathInfo = fileSystem.stat(areaDir(root, area), path)

    fun readText(
        root: String,
        path: String,
        charset: Charset = StandardCharsets.UTF_8,
    ): String = fileSystem.readText(filesDir(root), path, charset)

    fun readTextSnapshot(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): WorkspaceTextSnapshot = fileSystem.readTextSnapshot(areaDir(root, area), path)

    fun writeTextWithRevision(
        root: String,
        path: String,
        text: String,
        expectedRevision: String,
        guard: WorkspaceTextWriteGuard? = null,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): WorkspaceTextWriteResult =
        fileSystem.writeTextWithRevision(areaDir(root, area), path, text, expectedRevision, guard)

    fun mkdir(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): WorkspaceFileEntry = fileSystem.mkdir(areaDir(root, area), path)

    /** FILES only; requires the workspace and parent directory to already exist. */
    fun createFile(
        root: String,
        path: String,
        text: String = "",
        charset: Charset = StandardCharsets.UTF_8,
    ): WorkspaceFileEntry = fileSystem.createFile(filesDir(root), path, text, charset)

    /** FILES only; unlike mkdir, never adopts an existing directory or creates parents. */
    fun createDirectory(root: String, path: String): WorkspaceFileEntry =
        fileSystem.createDirectory(filesDir(root), path)

    /** Exclusive empty directory creation in [area] (FILES or LINUX); never adopts existing dirs or creates parents. */
    fun createDirectory(root: String, path: String, area: WorkspaceStorageArea): WorkspaceFileEntry =
        fileSystem.createDirectory(areaDir(root, area), path)

    fun writeText(
        root: String,
        path: String,
        text: String,
        overwrite: Boolean = true,
        charset: Charset = StandardCharsets.UTF_8,
    ): WorkspaceFileEntry = fileSystem.writeText(filesDir(root), path, text, overwrite, charset)

    fun importFile(
        root: String,
        destinationPath: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry {
        val areaRoot = areaDir(root, area)
        val targetPath = if (destinationPath.isBlank()) fileName else "$destinationPath/$fileName"
        return fileSystem.importBytes(areaRoot, targetPath, inputStream)
    }

    /**
     * 整文件夹导入: [treeRoot] 是上层对 ACTION_OPEN_DOCUMENT_TREE 返回 uri 的抽象
     * (WorkspaceImportNode), 保留根目录与全部层级, 同名根目录整体 " (n)" 重命名,
     * 失败/取消时删掉本次新建的根目录.
     */
    suspend fun importFolder(
        root: String,
        destinationPath: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
        treeRoot: WorkspaceImportNode,
    ): WorkspaceImportResult =
        treeImporter.import(areaDir(root, area), destinationPath, treeRoot)

    /**
     * 把选中的若干文件/目录打包成 ZIP 流式写入 [outputStream] (由本函数关闭).
     * 空选择/根目录/越界路径/符号链接一律拒绝, 细节见 [WorkspaceArchiveExporter].
     */
    suspend fun exportArchive(
        root: String,
        paths: List<String>,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
        outputStream: OutputStream,
    ): WorkspaceArchiveResult =
        archiveExporter.exportZip(areaDir(root, area), paths, outputStream)

    /**
     * 解压 [path] 指向的压缩包到它所在的目录 (单个顶层条目直接放, 多个包进以压缩包命名的文件夹,
     * 重名加 " (n)"); 先解到工作区 tmp 再整体移入, 失败/取消不留半成品. 见 [WorkspaceArchiveExtractor].
     */
    suspend fun extractArchive(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
        password: CharArray? = null,
        nameEncoding: String? = null,
        onProgress: (WorkspaceExtractProgress) -> Unit = {},
    ): WorkspaceExtractResult =
        archiveExtractor.extract(areaDir(root, area), tempDir(root), path, password, nameEncoding, onProgress)

    fun fileSize(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): Long {
        val file = fileSystem.resolve(areaDir(root, area), path)
        require(file.exists()) { "File does not exist: $path" }
        require(file.isFile) { "Path is not a file: $path" }
        return file.length()
    }

    fun resolveFile(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): File {
        val file = fileSystem.resolve(areaDir(root, area), path)
        require(file.exists()) { "File does not exist: $path" }
        require(file.isFile) { "Path is not a file: $path" }
        return file
    }

    fun exportFile(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
        outputStream: OutputStream,
    ) {
        val file = fileSystem.resolve(areaDir(root, area), path)
        require(file.exists()) { "File does not exist: $path" }
        require(file.isFile) { "Path is not a file: $path" }
        outputStream.use { out -> file.inputStream().use { it.copyTo(out) } }
    }

    /**
     * 把 Rootfs 内的绝对路径映射到宿主机上的真实文件。
     *
     * bind mount 的 source 本身就是 Android 侧的普通目录, 因此 /skills 这类挂载路径
     * 可以直接用文件 IO 访问, 无需经过 PRoot; 只是 Rootfs 目录里对应位置是个空挂载点,
     * 按 [WorkspaceStorageArea.LINUX] 解析必然落空。
     */
    fun resolveRootfsPath(
        root: String,
        path: String,
        mounts: List<WorkspaceBindMount> = bindMounts,
        deviceMounts: List<WorkspaceDeviceMount> = emptyList(),
        /** [WorkspaceFilesScope]: only `/workspace/<scope>` resolves under `/workspace`. */
        filesScope: String? = null,
        /** When false (lightweight no-Linux workspace), paths outside /workspace, exposed mounts & /device are rejected. */
        allowSystemRootfs: Boolean = true,
        exactName: Boolean = false,
    ): RootfsLocation {
        val trimmed = normalizeGuestPath(path, exactName)

        // Internal runtime/handoff directories are strictly for PRoot guest programs (xdg-open / bash HISTFILE),
        // never accessible via host file tools.
        if (isReservedFileToolPath(trimmed)) {
            throw IllegalArgumentException("Access to internal runtime path is not allowed: $path")
        }

        // /tmp/rikkihub/background is strictly owner-scoped and read-only for file tools:
        // never fall through to shared/private /tmp when no explicit required owner mount is passed.
        if (isReadOnlyFileToolPath(trimmed)) {
            val bgMount = mounts.firstOrNull {
                it.required && it.target.trimEnd('/') == BACKGROUND_LOG_GUEST_DIR
            } ?: throw IllegalArgumentException(
                "Background task log directory is not mounted for this context: $path"
            )
            val sourcePath = bgMount.source.toPath()
            require(!Files.isSymbolicLink(sourcePath)) {
                "Background task log mount source must not be a symbolic link"
            }
            val source = bgMount.source.canonicalFile
            require(source == bgMount.source.absoluteFile.normalize()) {
                "Background task log mount source changed: ${bgMount.target}"
            }
            require(Files.isDirectory(source.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                "Background task log directory is unavailable: ${bgMount.target}"
            }
            val rel = trimmed.removePrefix(BACKGROUND_LOG_GUEST_DIR).trimStart('/')
            return RootfsLocation(source, rel)
        }

        // /device 是保留命名空间: 未配置 / 未知 alias / source 失效都明确报错,
        // 绝不回落到 linuxDir 里的某个物理路径
        val deviceRoot = WorkspaceDeviceDirectoryGuard.DEVICE_GUEST_ROOT
        if (trimmed == deviceRoot || trimmed.startsWith("$deviceRoot/")) {
            val deviceBindings = deviceMounts.map { it.toBindMount() } +
                mounts.filter { it.required && it.target.startsWith("$deviceRoot/") }
            require(deviceBindings.isNotEmpty()) {
                "No device directories are configured for this workspace: $path"
            }
            require(trimmed != deviceRoot) {
                "Specify a device directory alias: $deviceRoot/<alias>"
            }
            val mount = deviceBindings.firstOrNull { m ->
                trimmed == m.target || trimmed.startsWith("${m.target}/")
            } ?: error("Unknown device directory: $path")
            val source = mount.source.canonicalFile
            require(source == mount.source.absoluteFile.normalize()) { "Device directory source changed: ${mount.target}" }
            require(source.isDirectory) {
                "Device directory is not connected: ${mount.target}"
            }
            val rel = trimmed.removePrefix(mount.target).trimStart('/')
            // canonical 解析仍在 source 内做, 越界/软链由 resolveRootfsFile 的
            // fileSystem.resolve 防线拦截
            return RootfsLocation(source, rel)
        }

        sortedBindMounts(mounts)
            .filterNot { mount ->
                val target = mount.target.trimEnd('/')
                isReservedFileToolPath(target) || isReadOnlyFileToolPath(target)
            }
            .forEach { mount ->
                val target = mount.target.trimEnd('/')
                if (trimmed == target) return RootfsLocation(mount.source, "")
                if (trimmed.startsWith("$target/")) {
                    return RootfsLocation(mount.source, trimmed.removePrefix("$target/"))
                }
            }

        if (trimmed == ROOTFS_WORKSPACE_DIR || trimmed.startsWith("$ROOTFS_WORKSPACE_DIR/")) {
            if (filesScope != null) {
                val relative = trimmed.removePrefix(ROOTFS_WORKSPACE_DIR).trimStart('/')
                // Same message whether or not the outside path exists.
                require(WorkspaceFilesScope.contains(filesScope, relative)) { WorkspaceFilesScope.outsideMessage(filesScope) }
                return RootfsLocation(
                    rootDir = WorkspaceFilesScope.resolveSource(filesDir(root), filesScope),
                    relativePath = relative.removePrefix(filesScope).trimStart('/'),
                )
            }
            return RootfsLocation(
                rootDir = filesDir(root),
                relativePath = trimmed.removePrefix(ROOTFS_WORKSPACE_DIR).trimStart('/'),
            )
        }

        // 无 Linux 轻量工作区硬防线：拦截一切系统路径（放在 KERNEL_FS_MOUNTS 与 /tmp 隔离绑定之前，
        // 且用 require 抛 IllegalArgumentException，保证 Web rootfs-file 准确映射 404 而非 500）。
        require(allowSystemRootfs) {
            "Linux environment is not installed for this workspace; only /workspace and mounted directories are accessible: $path"
        }

        // 共享模式下 /tmp 与 /var/tmp 按工作区严格隔离，宿主机侧与 PRoot 容器侧同源。
        if (isSharedRuntime(root)) {
            if (trimmed == "/tmp" || trimmed.startsWith("/tmp/")) {
                val guestTmp = ensureGuestTempDir(File(tempDir(root), GUEST_TMP_SUBDIR))
                return RootfsLocation(guestTmp, trimmed.removePrefix("/tmp").trimStart('/'))
            }
            if (trimmed == "/var/tmp" || trimmed.startsWith("/var/tmp/")) {
                val guestVarTmp = ensureGuestTempDir(File(tempDir(root), GUEST_VAR_TMP_SUBDIR))
                return RootfsLocation(guestVarTmp, trimmed.removePrefix("/var/tmp").trimStart('/'))
            }
        }

        // 内核伪文件系统: 显式拒绝, 而不是回落到一个必然读不到的物理路径
        KERNEL_FS_MOUNTS.firstOrNull { trimmed == it || trimmed.startsWith("$it/") }?.let {
            error("$it is a kernel filesystem and cannot be read as a file, use workspace_shell instead")
        }

        return RootfsLocation(linuxDir(root), trimmed.trimStart('/'))
    }

    fun rootfsFileSize(
        root: String,
        path: String,
        mounts: List<WorkspaceBindMount> = bindMounts,
        filesScope: String? = null,
        allowSystemRootfs: Boolean = true,
    ): Long = resolveRootfsFile(root, path, mounts, filesScope, allowSystemRootfs).also { it.requireReadableFile(path) }.length()

    fun exportRootfsFile(
        root: String,
        path: String,
        outputStream: OutputStream,
        mounts: List<WorkspaceBindMount> = bindMounts,
        filesScope: String? = null,
        allowSystemRootfs: Boolean = true,
    ) {
        val file = resolveRootfsFile(root, path, mounts, filesScope, allowSystemRootfs)
        val input = openRootfsInputStream(file, path)
        outputStream.use { out -> input.use { it.copyTo(out) } }
    }

    fun openRootfsFileBounded(
        root: String,
        path: String,
        maxBytes: Long,
        mounts: List<WorkspaceBindMount> = bindMounts,
        filesScope: String? = null,
        allowSystemRootfs: Boolean = true,
    ): InputStream {
        val file = resolveRootfsFile(root, path, mounts, filesScope, allowSystemRootfs)
        return BoundedRootfsInputStream(openRootfsInputStream(file, path), maxBytes)
    }

    fun rootfsStat(
        root: String,
        path: String,
        mounts: List<WorkspaceBindMount> = bindMounts,
        filesScope: String? = null,
        allowSystemRootfs: Boolean = true,
    ): WorkspacePathInfo {
        val location = resolveRootfsPath(root, path, mounts, filesScope = filesScope, allowSystemRootfs = allowSystemRootfs, exactName = true)
        val file = resolveVerifiedLocationFile(location, path, noFollow = isReadOnlyFileToolPath(normalizeGuestPath(path, exactName = true)))
        return WorkspacePathInfo(
            path = path,
            exists = file.exists(),
            isDirectory = file.isDirectory,
            isFile = file.isFile,
            sizeBytes = if (file.isFile) file.length() else 0L,
            updatedAt = if (file.exists()) file.lastModified() else 0L,
        )
    }

    fun listRootfs(
        root: String,
        path: String,
        mounts: List<WorkspaceBindMount> = bindMounts,
        filesScope: String? = null,
        allowSystemRootfs: Boolean = true,
    ): List<WorkspaceFileEntry> {
        val readOnlyBg = isReadOnlyFileToolPath(normalizeGuestPath(path, exactName = true))
        val location = resolveRootfsPath(root, path, mounts, filesScope = filesScope, allowSystemRootfs = allowSystemRootfs, exactName = true)
        val file = resolveVerifiedLocationFile(location, path, noFollow = readOnlyBg)
        require(file.exists()) { "The path $path does not exist. Please provide a valid path." }
        require(file.isDirectory) { "Path is not a directory: $path" }
        val prefix = path.trimEnd('/').ifBlank { "" }
        return fileSystem.list(location.rootDir, location.relativePath)
            .let { entries -> if (readOnlyBg) entries.filterNot { it.symbolicLink } else entries }
            .map { entry ->
                val absolute = if (prefix.isEmpty() || prefix == "/") {
                    "/${entry.name}"
                } else {
                    "$prefix/${entry.name}"
                }
                entry.copy(path = absolute)
            }
    }

    fun writeRootfsText(
        root: String,
        path: String,
        text: String,
        overwrite: Boolean,
        charset: Charset = StandardCharsets.UTF_8,
        mounts: List<WorkspaceBindMount> = bindMounts,
        filesScope: String? = null,
        allowSystemRootfs: Boolean = true,
        createMissingParents: Boolean = false,
    ): WorkspaceFileEntry {
        if (!overwrite && !createMissingParents) {
            // The ordinary rootfs resolver trims and normalizes guest paths. Do
            // not let that rewrite an exclusive creation leaf or erase traversal.
            if (!path.startsWith('/')) {
                throw WorkspaceFileOperationException(
                    WorkspaceFileOperationException.INVALID_PATH,
                    "Creation requires an absolute guest path",
                )
            }
            workspaceCreationSegments(path.removePrefix("/"))
        }
        if (isReadOnlyFileToolPath(normalizeGuestPath(path, exactName = true))) {
            throw IllegalArgumentException("Background task log directory is read-only: $path")
        }
        val location = resolveRootfsPath(root, path, mounts, filesScope = filesScope, allowSystemRootfs = allowSystemRootfs, exactName = true)
        val relative = location.relativePath.ifBlank {
            error("Refusing to write workspace root: $path")
        }
        return fileSystem.writeText(location.rootDir, relative, text, overwrite, charset, createMissingParents)
            .copy(path = path, name = path.trimEnd('/').substringAfterLast('/').ifBlank { "/" })
    }

    /** Deletes a single file resolved via [resolveRootfsPath] (respects per-workspace /tmp isolation). */
    fun deleteRootfsFile(
        root: String,
        path: String,
        mounts: List<WorkspaceBindMount> = bindMounts,
        filesScope: String? = null,
        allowSystemRootfs: Boolean = true,
    ): Boolean {
        if (isReadOnlyFileToolPath(normalizeGuestPath(path, exactName = true))) {
            throw IllegalArgumentException("Background task log directory is read-only: $path")
        }
        val file = resolveRootfsFile(root, path, mounts, filesScope, allowSystemRootfs)
        if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
        require(!Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "Refusing to delete directory via deleteRootfsFile: $path"
        }
        return Files.deleteIfExists(file.toPath())
    }

    /**
     * Host file behind a guest [path]; goes through [resolveRootfsPath], so traversal, files outside a
     * [filesScope] and links leaving the backing directory are refused. Does not check that it exists.
     */
    fun resolveRootfsFile(
        root: String,
        path: String,
        mounts: List<WorkspaceBindMount> = bindMounts,
        filesScope: String? = null,
        allowSystemRootfs: Boolean = true,
    ): File {
        val location = resolveRootfsPath(root, path, mounts, filesScope = filesScope, allowSystemRootfs = allowSystemRootfs, exactName = true)
        return resolveVerifiedLocationFile(
            location = location,
            guestPath = path,
            noFollow = isReadOnlyFileToolPath(normalizeGuestPath(path, exactName = true)),
        )
    }

    private fun resolveVerifiedLocationFile(
        location: RootfsLocation,
        guestPath: String,
        noFollow: Boolean,
    ): File {
        val canonicalRoot = location.rootDir.canonicalFile
        if (noFollow && location.relativePath.isNotEmpty()) {
            var current = canonicalRoot
            for (segment in location.relativePath.split('/').filter { it.isNotEmpty() && it != "." }) {
                current = File(current, segment)
                require(!Files.isSymbolicLink(current.toPath())) {
                    "Refusing to follow symbolic link in background log directory: $guestPath"
                }
            }
        }
        val resolved = fileSystem.resolveStoredPath(canonicalRoot, location.relativePath)
        if (noFollow) {
            require(!Files.isSymbolicLink(resolved.toPath())) {
                "Refusing to follow symbolic link in background log directory: $guestPath"
            }
        }
        return resolved
    }

    private fun openRootfsInputStream(file: File, guestPath: String): InputStream {
        if (isReadOnlyFileToolPath(normalizeGuestPath(guestPath, exactName = true))) {
            val path = file.toPath()
            require(Files.exists(path, LinkOption.NOFOLLOW_LINKS)) { "File does not exist: $guestPath" }
            require(!Files.isSymbolicLink(path)) {
                "Refusing to follow symbolic link in background log directory: $guestPath"
            }
            require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) { "Path is not a file: $guestPath" }
            return Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)
        }
        file.requireReadableFile(guestPath)
        return file.inputStream()
    }

    private fun normalizeGuestPath(path: String, exactName: Boolean = false): String {
        val normalizedRaw = path.replace('\\', '/')
        require('\u0000' !in normalizedRaw && normalizedRaw.trim().startsWith("/")) { "Invalid rootfs path" }
        require(normalizedRaw.split('/').none { it == ".." }) { "Path escapes workspace root: parent traversal is not allowed" }
        val normalized = if (exactName) normalizedRaw.trimStart() else normalizedRaw.trim()
        return "/" + normalized.split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")
    }

    private fun File.requireReadableFile(path: String) {
        require(exists()) { "File does not exist: $path" }
        require(isFile) { "Path is not a file: $path" }
    }

    fun deleteFile(
        root: String,
        path: String,
        recursive: Boolean = false,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): Boolean =
        fileSystem.delete(areaDir(root, area), path, recursive)

    /**
     * 多选批量删除: 全部路径先整体校验 (根/越界/符号链接拒绝, 祖先去重) 后逐项
     * 串行删除, 单项失败不影响其余; 目录递归删除且不跟随符号链接.
     * 详见 [WorkspaceBatchDeleter].
     */
    suspend fun deleteFiles(
        root: String,
        paths: List<String>,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): WorkspaceDeleteResult =
        batchDeleter.deleteBatch(areaDir(root, area), paths)

    fun moveFile(root: String, source: String, target: String, overwrite: Boolean = false): WorkspaceFileEntry =
        fileSystem.move(filesDir(root), source, target, overwrite)

    fun copyFile(root: String, source: String, target: String): WorkspaceFileEntry =
        fileSystem.copy(filesDir(root), source, target)

    /** Move or copy FILES entries into a FILES folder of [targetRoot] (may equal [sourceRoot]); see [WorkspaceFileTransfer]. */
    suspend fun transferFiles(
        sourceRoot: String,
        paths: List<String>,
        targetRoot: String,
        targetDir: String,
        mode: WorkspaceTransferMode,
        onProgress: (WorkspaceTransferProgress) -> Unit = {},
    ): WorkspaceTransferResult =
        fileTransfer.transferBatch(filesDir(sourceRoot), paths, filesDir(targetRoot), targetDir, mode, onProgress)

    /** Copies [paths] of a host directory [sourceRoot] into [area] of workspace [root] (same rules as [transferFiles]). */
    suspend fun importFromHost(
        sourceRoot: File,
        paths: List<String>,
        root: String,
        area: WorkspaceStorageArea,
        targetDir: String,
        onProgress: (WorkspaceTransferProgress) -> Unit = {},
    ): WorkspaceTransferResult =
        fileTransfer.transferBatch(sourceRoot, paths, areaDir(root, area), targetDir, WorkspaceTransferMode.COPY, onProgress)

    /** All of the host folder [sourceDir] as a new folder [name] in [area]/[targetDir] (see [WorkspaceFileTransfer.copyFolder]). */
    suspend fun importFolderFromHost(
        sourceDir: File,
        name: String,
        root: String,
        area: WorkspaceStorageArea,
        targetDir: String,
        onProgress: (WorkspaceTransferProgress) -> Unit = {},
    ): WorkspaceTransferItemResult = fileTransfer.copyFolder(sourceDir, areaDir(root, area), targetDir, name, onProgress)

    fun glob(root: String, pattern: String, path: String = ""): List<WorkspaceFileEntry> =
        fileSystem.glob(filesDir(root), pattern, path)

    fun grep(
        root: String,
        query: String,
        path: String = "",
        regex: Boolean = false,
        ignoreCase: Boolean = true,
        includeGlob: String? = null,
    ): List<WorkspaceSearchMatch> =
        fileSystem.grep(filesDir(root), query, path, regex, ignoreCase, includeGlob)

    fun executeCommand(
        root: String,
        command: String,
        cwd: String = "",
        timeoutMillis: Long = DEFAULT_COMMAND_TIMEOUT_MS,
        stdin: ByteArray? = null,
        exposedTargets: Set<String> = OPTIONAL_AGENT_MOUNT_TARGETS,
        shellCompatibilityMode: Boolean = false,
        /** 已连接设备目录; 传给 shell 后端作为 required bind mount, 默认空不回归旧行为 */
        deviceMounts: List<WorkspaceDeviceMount> = emptyList(),
        /** [WorkspaceFilesScope]; [cwd] stays FILES-relative and must be inside it (blank = the scope). */
        filesScope: String? = null,
        /** Optional per-command binds (e.g. same-owner `/tmp/rikkihub/background` prepared via [prepareBackgroundLogBindMount]). */
        extraBinds: List<WorkspaceBindMount> = emptyList(),
    ): WorkspaceCommandResult {
        val context = buildShellContext(
            root = root,
            command = command,
            cwd = cwd,
            timeoutMillis = timeoutMillis,
            stdin = stdin,
            exposedTargets = exposedTargets,
            shellCompatibilityMode = shellCompatibilityMode,
            deviceMounts = deviceMounts,
            filesScope = filesScope,
            extraBinds = extraBinds,
        )
        return shellRunner.execute(context)
    }

    /**
     * Prepares the owner-scoped `/tmp/rikkihub/background` bind mount and creates the real non-symlink
     * nested mountpoint under shared `guest-tmp` or private `linux/tmp` so PRoot binds it cleanly after `/tmp`.
     */
    fun prepareBackgroundLogBindMount(root: String, ownerLogDir: File): WorkspaceBindMount {
        val verifiedOwnerLogDir = WorkspaceBackgroundLog.resolveOwnerLogDir(ownerLogDir, createIfMissing = true)
        val ownerPath = verifiedOwnerLogDir.toPath()
        val forbiddenRoots = listOf(
            filesDir(root),
            linuxDir(root),
            privateLinuxDir(root),
            tempDir(root),
        ).map { it.canonicalFile.toPath() }
        require(forbiddenRoots.none { ownerPath.startsWith(it) }) {
            "Background log directory must live outside workspace files, rootfs, and temp directories"
        }
        ensureBackgroundLogMountPoint(root)
        return WorkspaceBindMount(
            source = verifiedOwnerLogDir,
            target = BACKGROUND_LOG_GUEST_DIR,
            required = true,
        )
    }

    /**
     * Starts a local background shell command using the same cwd, filesScope, device mounts,
     * shared runtime isolation, and compatibility settings as [executeCommand], without foreground timeout.
     */
    fun startBackgroundCommand(
        root: String,
        command: String,
        taskId: String,
        ownerLogDir: File,
        cwd: String = "",
        exposedTargets: Set<String> = OPTIONAL_AGENT_MOUNT_TARGETS,
        shellCompatibilityMode: Boolean = false,
        deviceMounts: List<WorkspaceDeviceMount> = emptyList(),
        filesScope: String? = null,
        extraBinds: List<WorkspaceBindMount> = emptyList(),
        maxLogBytes: Long = WorkspaceBackgroundLog.DEFAULT_MAX_LOG_BYTES,
    ): WorkspaceBackgroundCommand {
        WorkspaceBackgroundLog.validateTaskId(taskId)
        require(extraBinds.none { it.target.trimEnd('/') == BACKGROUND_LOG_GUEST_DIR }) {
            "Background log mount is managed automatically and cannot be overridden in extraBinds"
        }
        val backgroundMount = prepareBackgroundLogBindMount(root, ownerLogDir)
        val logFile = WorkspaceBackgroundLog.resolveLogFileForCreation(backgroundMount.source, taskId)
        val context = buildShellContext(
            root = root,
            command = command,
            cwd = cwd,
            timeoutMillis = 0L,
            stdin = null,
            exposedTargets = exposedTargets,
            shellCompatibilityMode = shellCompatibilityMode,
            deviceMounts = deviceMounts,
            filesScope = filesScope,
            extraBinds = extraBinds + backgroundMount,
        )
        return shellRunner.startBackground(
            context = context,
            logFile = logFile,
            taskId = taskId,
            maxLogBytes = maxLogBytes,
        )
    }

    private fun buildShellContext(
        root: String,
        command: String,
        cwd: String,
        timeoutMillis: Long,
        stdin: ByteArray?,
        exposedTargets: Set<String>,
        shellCompatibilityMode: Boolean,
        deviceMounts: List<WorkspaceDeviceMount>,
        filesScope: String?,
        extraBinds: List<WorkspaceBindMount>,
    ): WorkspaceShellContext {
        require(command.isNotBlank()) { "Command is required" }
        val effectiveCwd = if (filesScope == null) cwd else {
            val relative = WorkspaceFilesScope.normalize(cwd) ?: filesScope
            require(WorkspaceFilesScope.contains(filesScope, relative)) { WorkspaceFilesScope.outsideMessage(filesScope) }
            WorkspaceFilesScope.resolveSource(filesDir(root), filesScope)
            relative
        }
        val workingDir = fileSystem.resolve(filesDir(root), effectiveCwd)
        require(workingDir.exists()) { "Working directory does not exist: $effectiveCwd" }
        require(workingDir.isDirectory) { "Working path is not a directory: $effectiveCwd" }

        return WorkspaceShellContext(
            root = root,
            command = command,
            cwd = effectiveCwd,
            filesDir = filesDir(root),
            linuxDir = linuxDir(root),
            tempDir = tempDir(root),
            workingDir = workingDir,
            timeoutMillis = timeoutMillis,
            stdin = stdin,
            bindMounts = buildRuntimeBindMounts(
                root = root,
                exposedTargets = exposedTargets,
                deviceMounts = deviceMounts,
                extraBinds = extraBinds,
            ),
            deviceMounts = deviceMounts,
            shellCompatibilityMode = shellCompatibilityMode,
            filesScope = filesScope,
        )
    }

    private fun ensureBackgroundLogMountPoint(root: String) {
        if (isSharedRuntime(root)) {
            val guestTmp = ensureGuestTempDir(File(tempDir(root), GUEST_TMP_SUBDIR))
            resolveVerifiedRootfsTempDir(guestTmp, BACKGROUND_LOG_TMP_RELATIVE_PATH, createIfMissing = true)
                ?: throw IllegalStateException("Unsafe background log mountpoint under shared guest tmp")
            return
        }
        val linux = linuxDir(root)
        val linuxPath = linux.toPath()
        if (Files.isSymbolicLink(linuxPath)) {
            throw IllegalStateException("Workspace rootfs directory must not be a symbolic link")
        }
        if (!Files.isDirectory(linuxPath, LinkOption.NOFOLLOW_LINKS)) {
            return
        }
        RootfsPatcher.withPatchLock(linux) {
            val tmpDir = resolveVerifiedRootfsTempDir(linux, "tmp", createIfMissing = true)
                ?: throw IllegalStateException("Unsafe /tmp directory in workspace rootfs")
            applyTempDirStickyMode(tmpDir)
            resolveVerifiedRootfsTempDir(tmpDir, BACKGROUND_LOG_TMP_RELATIVE_PATH, createIfMissing = true)
                ?: throw IllegalStateException("Unsafe background log mountpoint under rootfs /tmp")
        }
    }

    private fun requireValidRoot(root: String) {
        require(root.matches(ROOT_NAME_REGEX) && root != "." && root != "..") {
            "Invalid workspace root name: $root"
        }
    }

    private fun areaDir(root: String, area: WorkspaceStorageArea): File = when (area) {
        WorkspaceStorageArea.FILES -> filesDir(root)
        WorkspaceStorageArea.LINUX -> linuxDir(root)
    }

    fun cleanupAllTempDirs(skipShared: Boolean = false) {
        val roots = baseDir.listFiles()?.filter { it.isDirectory } ?: emptyList()
        for (dir in roots) {
            val root = dir.name
            // Retired SSH mirrors live beside active workspaces. Their contents are no longer managed here.
            if (root.endsWith(".remote") || !root.matches(ROOT_NAME_REGEX) || root == "." || root == "..") continue
            // PRoot & per-workspace guest temp files (shell_state/.bash_history is outside tmp/ and preserved)
            WorkspaceSafeDelete.deleteTreeNoFollow(tempDir(root))
            // Private rootfs /tmp and /var/tmp contents (keep mountpoint dirs & permissions intact)
            val privateLinux = privateLinuxDir(root)
            if (privateLinux.isDirectory) {
                cleanRootfsTempContents(privateLinux)
            }
        }
        // Clean shared runtime /tmp and /var/tmp contents once under patch lock, preserving mountpoint dirs
        if (!skipShared) {
            sharedLinuxDirProvider?.invoke()?.takeIf { it.isDirectory }?.let(::cleanRootfsTempContents)
        }
    }

    private fun cleanRootfsTempContents(rootfsDir: File) {
        RootfsPatcher.withPatchLock(rootfsDir) {
            ROOTFS_TEMP_RELATIVE_PATHS.forEach { rel ->
                val dir = resolveVerifiedRootfsTempDir(rootfsDir, rel, createIfMissing = false) ?: return@forEach
                WorkspaceSafeDelete.cleanDirectoryContentsNoFollow(dir)
                applyTempDirStickyMode(dir)
            }
        }
    }

    companion object {
        /** Creates & canonicalizes a guest-writable tmp directory (`01777` + canonical path for Android `/data/data` symlink). */
        fun ensureGuestTempDir(dir: File): File {
            val path = dir.toPath()
            if (!Files.isSymbolicLink(path)) {
                dir.mkdirs()
            }
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                applyTempDirStickyMode(dir)
            }
            return dir.canonicalFile
        }

        /** Per-workspace isolation mounts for shared Linux runtimes (`/tmp`, `/var/tmp`, `/run/rikkihub/ws_state`). */
        fun perWorkspaceIsolationBinds(tempDir: File, shellStateDir: File): List<WorkspaceBindMount> {
            val guestTmp = ensureGuestTempDir(File(tempDir, GUEST_TMP_SUBDIR))
            val guestVarTmp = ensureGuestTempDir(File(tempDir, GUEST_VAR_TMP_SUBDIR))
            val stateDir = shellStateDir.apply { mkdirs() }.canonicalFile
            return listOf(
                WorkspaceBindMount(source = guestTmp, target = "/tmp", required = true),
                WorkspaceBindMount(source = guestVarTmp, target = "/var/tmp", required = true),
                WorkspaceBindMount(source = stateDir, target = GUEST_WS_STATE_DIR, required = true),
            )
        }

        /** True when [normalizedGuestPath] targets an internal runtime path forbidden to file tools. */
        fun isReservedFileToolPath(normalizedGuestPath: String): Boolean {
            val clean = normalizedGuestPath.trimEnd('/').ifEmpty { "/" }
            return FILE_TOOL_RESERVED_PATHS.any { reserved ->
                clean == reserved || clean.startsWith("$reserved/")
            }
        }

        /** True when [normalizedGuestPath] targets the owner-scoped background log directory (read-only for file tools). */
        fun isReadOnlyFileToolPath(normalizedGuestPath: String): Boolean {
            val clean = normalizedGuestPath.trimEnd('/').ifEmpty { "/" }
            return clean == BACKGROUND_LOG_GUEST_DIR || clean.startsWith("$BACKGROUND_LOG_GUEST_DIR/")
        }

        /** Rootfs 是否可用，以 /bin/sh 存在为准 */
        fun isUsableRootfs(linuxDir: File): Boolean =
            linuxDir.isDirectory && linuxDir.hasRootfsEntry("bin/sh")

        /** Rootfs 内使用的 shell：优先 bash，没有时（如 Alpine minirootfs）回退到 /bin/sh */
        fun rootfsShell(linuxDir: File): String =
            if (linuxDir.hasRootfsEntry("bin/bash")) "/bin/bash" else "/bin/sh"

        // Alpine 等发行版的 /bin/sh 是指向 /bin/busybox 的绝对路径软链，在宿主机上解析不到目标，
        // 只有 proot 内才能正确解析，所以软链本身存在即视为存在
        private fun File.hasRootfsEntry(path: String): Boolean {
            val entry = File(this, path)
            return entry.isFile || java.nio.file.Files.isSymbolicLink(entry.toPath())
        }

        private const val FILES_DIR = "files"
        private const val LINUX_DIR = "linux"
        private const val TEMP_DIR = "tmp"
        private const val SHELL_STATE_DIR = "shell_state"
        const val PROOT_TEMP_SUBDIR = "proot"
        const val GUEST_TMP_SUBDIR = "guest-tmp"
        const val GUEST_VAR_TMP_SUBDIR = "guest-var-tmp"
        const val GUEST_WS_STATE_DIR = "/run/rikkihub/ws_state"
        const val BACKGROUND_LOG_GUEST_DIR = "/tmp/rikkihub/background"
        private const val BACKGROUND_LOG_TMP_RELATIVE_PATH = "rikkihub/background"
        const val SHARED_HISTFILE = "$GUEST_WS_STATE_DIR/.bash_history"
        const val DEFAULT_COMMAND_TIMEOUT_MS = 30_000L

        /** Rootfs 内工作区文件区的挂载点 */
        const val ROOTFS_WORKSPACE_DIR = "/workspace"

        /** 由宿主机透传的内核伪文件系统, 只能通过 shell 访问 */
        val KERNEL_FS_MOUNTS = listOf("/dev", "/proc", "/sys")

        /** Internal PRoot/handoff mount points never exposed to host or guest file tools. */
        val FILE_TOOL_RESERVED_PATHS = setOf(
            WorkspaceUrlHandoff.GUEST_DIR,
            GUEST_WS_STATE_DIR,
            "/.rikkihub-agy",
        )

        /** 可由工作区开关单独暴露给 agent 的全局目录 */
        val OPTIONAL_AGENT_MOUNT_TARGETS = setOf("/skills", "/builtin_skills", "/upload", "/tool_outputs", "/subagent_runs")

        private val ROOT_NAME_REGEX = Regex("[A-Za-z0-9._-]+")
    }
}

/** Rootfs 内绝对路径在宿主机上的落点 */
data class RootfsLocation(
    val rootDir: File,
    val relativePath: String,
)

class WorkspaceFileReadLimitExceededException(val bytesRead: Long) :
    IOException("File exceeds the read limit after $bytesRead bytes")

internal class BoundedRootfsInputStream(
    private val stream: InputStream,
    private val maxBytes: Long,
) : InputStream() {
    private var remaining = maxBytes

    override fun read(): Int {
        if (remaining < 0) throw WorkspaceFileReadLimitExceededException(maxBytes + 1)
        val value = stream.read()
        if (value >= 0) countBytes(1)
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (remaining < 0) throw WorkspaceFileReadLimitExceededException(maxBytes + 1)
        val count = stream.read(buffer, offset, if (remaining < length) remaining.toInt() + 1 else length)
        if (count > 0) countBytes(count)
        return count
    }

    private fun countBytes(count: Int) {
        remaining -= count
        if (remaining < 0) throw WorkspaceFileReadLimitExceededException(maxBytes + 1)
    }

    override fun close() = stream.close()
}
