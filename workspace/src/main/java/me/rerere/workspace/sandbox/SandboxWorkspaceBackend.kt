package me.rerere.workspace.sandbox

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsEnvironment
import me.rerere.workspace.RootfsInstallProgress
import me.rerere.workspace.WORKSPACE_TEMP_FILE_PREFIX
import me.rerere.workspace.WorkspaceArchiveExtractor
import me.rerere.workspace.WorkspaceArchiveResult
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceConfig
import me.rerere.workspace.WorkspaceDeleteItemResult
import me.rerere.workspace.WorkspaceDeleteResult
import me.rerere.workspace.WorkspaceExtractProgress
import me.rerere.workspace.WorkspaceExtractResult
import me.rerere.workspace.WorkspaceFileAlreadyExistsException
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceFileOperationException
import me.rerere.workspace.WorkspaceFileReadLimitExceededException
import me.rerere.workspace.WorkspaceFileRevisionConflictException
import me.rerere.workspace.WorkspaceFileSystem
import me.rerere.workspace.WorkspaceFileTransfer
import me.rerere.workspace.WorkspaceFilesScope
import me.rerere.workspace.WorkspaceImportNode
import me.rerere.workspace.WorkspaceImportResult
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceMountSelection
import me.rerere.workspace.WorkspaceNames
import me.rerere.workspace.WorkspacePathInfo
import me.rerere.workspace.WorkspacePty
import me.rerere.workspace.WorkspaceSearchMatch
import me.rerere.workspace.WorkspaceShellRequest
import me.rerere.workspace.WorkspaceSourceText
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
import me.rerere.workspace.WorkspaceTreeImporter
import me.rerere.workspace.collectTextMatches
import me.rerere.workspace.validateWorkspaceRevision
import me.rerere.workspace.workspaceCreationSegments
import me.rerere.workspace.workspaceRevision
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.FileSystems
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext

/**
 * 基于 E2B 协议（控制面 REST + 数据面 envd Connect RPC / `/files`）的云沙箱 [WorkspaceBackend]。
 *
 * 边界与防计费约束：
 * - 绝不把沙箱路径解释为宿主机 [File]；[resolveLocalFile] 与 [resolveRootfsFile] 恒返回 null。
 * - [ensureWorkspace] 与 [workspaceExists] 零网络请求，绝不触发创建或唤醒计费。
 * - 浏览空列表、stat、glob、grep 与只读预览均不懒创建；[checkFileChanged] 与 `*WithoutWake` 方法额外保证不唤醒 `PAUSED` 实例。
 * - 仅获准的命令执行与创建性写操作触发懒创建；所有写入统一经 `/tmp` 暂存并在沙箱内原子替换。
 * - 无本机 Linux、无 PTY 交互终端、无本地子进程、无 PRoot 后台启动能力；相关入口显式拒绝。
 * - 远端实例删除须由上层在 `runtimeGate.closeWorkspace` 与删库之前通过 [SandboxSessions.delete] 完成；
 *   [deleteWorkspace] 仅清内存缓存与本机残留目录，不依赖删行后再删远端。
 */
class SandboxWorkspaceBackend(
    private val sessions: SandboxSessions,
    private val targetProvider: (root: String) -> SandboxWorkspaceTarget?,
    private val localBackend: LocalWorkspaceBackend,
    private val localTempRoot: File,
    private val config: WorkspaceConfig = WorkspaceConfig(),
) : WorkspaceBackend {

    private val rootMutexes = ConcurrentHashMap<String, Mutex>()

    private fun <T> withRootLock(root: String, block: () -> T): T {
        val mutex = rootMutexes.computeIfAbsent(root) { Mutex() }
        return runBlocking {
            mutex.lock()
            try {
                block()
            } finally {
                mutex.unlock()
            }
        }
    }

    private suspend fun <T> withSuspendingRootLock(root: String, block: suspend () -> T): T =
        rootMutexes.computeIfAbsent(root) { Mutex() }.withLock { block() }

    private fun requireTarget(root: String): SandboxWorkspaceTarget =
        targetProvider(root) ?: throw SandboxConfigMissingException(
            "Cloud sandbox is not configured or missing credentials for workspace: $root",
        )

    private fun workspaceDirOf(target: SandboxWorkspaceTarget): String =
        normalizeSandboxWorkspaceDir(target.config.workspaceDir)

    private fun <T> withSandbox(
        target: SandboxWorkspaceTarget,
        operationMillis: Long = DEFAULT_OP_TIMEOUT_MS,
        createIfMissing: Boolean,
        wakeIfPaused: Boolean = true,
        retryOnPaused: Boolean = true,
        block: (E2bEnvd, String) -> T,
    ): T {
        val workspaceDir = workspaceDirOf(target)
        return sessions.use(
            workspaceId = target.workspaceId,
            config = target.config,
            operationMillis = operationMillis,
            createIfMissing = createIfMissing,
            wakeIfPaused = wakeIfPaused,
            retryOnPaused = retryOnPaused,
        ) { envd ->
            block(envd, workspaceDir)
        }
    }

    // ---- 零网络状态查询与缓存控制（供 Android 服务层与只读预览直接调用） ----------------------------

    /** 按 workspaceId 读取非敏感内存运行态投影（零网络、零密钥） */
    fun runtimeProjectionByWorkspaceId(workspaceId: String): SandboxSessions.RuntimeProjection =
        sessions.runtimeProjection(workspaceId)

    /** 读取最近已知内存态，零网络请求；无持久化实例返回 [SandboxStatus.NONE]，未配置返回 null */
    fun cachedStatus(root: String): SandboxStatus? =
        targetProvider(root)?.let { sessions.cachedStatus(it.workspaceId) }

    /**
     * 当前活实例实际生效的公网主机名（`<sandboxId>.<domain>`）；
     * 零网络请求；仅在存在持久化实例、方案 A 下公网端口开启且域名校验通过时返回非空。
     */
    fun effectivePublicHost(root: String): String? =
        targetProvider(root)?.let { sessions.effectivePublicHost(it.workspaceId, it.config) }

    /** 仅清内存会话缓存，不发起远端调用 */
    fun evictSessionCache(root: String) {
        targetProvider(root)?.let { sessions.evictCache(it.workspaceId) }
    }

    // ---- 零误唤醒只读预览接口（供 fileSnapshotForFirstMessage / readTextSnapshotForPreview / readRootfsPreview / ToolReview.capture） ----

    fun listFilesWithoutWake(
        root: String,
        path: String = "",
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): List<WorkspaceFileEntry> = listFilesInternal(root, path, area, wakeIfPaused = false)

    fun statWithoutWake(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): WorkspacePathInfo = statInternal(root, path, area, wakeIfPaused = false)

    fun readTextWithoutWake(
        root: String,
        path: String,
    ): String = readTextInternal(root, path, wakeIfPaused = false)

    fun readTextSnapshotWithoutWake(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): WorkspaceTextSnapshot = readTextSnapshotInternal(root, path, area, wakeIfPaused = false)

    fun rootfsStatWithoutWake(
        root: String,
        path: String,
        mounts: WorkspaceMountSelection,
    ): WorkspacePathInfo = rootfsStatInternal(root, path, mounts, wakeIfPaused = false)

    fun listRootfsWithoutWake(
        root: String,
        path: String,
        mounts: WorkspaceMountSelection,
    ): List<WorkspaceFileEntry> = listRootfsInternal(root, path, mounts, wakeIfPaused = false)

    fun <T> readRootfsFileBoundedWithoutWake(
        root: String,
        path: String,
        maxBytes: Long,
        mounts: WorkspaceMountSelection,
        read: (InputStream) -> T,
    ): T = readRootfsFileBoundedInternal(root, path, maxBytes, mounts, wakeIfPaused = false, read = read)

    fun exportFileWithoutWake(
        root: String,
        path: String,
        area: WorkspaceStorageArea,
        outputStream: OutputStream,
    ) = exportFileInternal(root, path, area, outputStream, wakeIfPaused = false)

    fun exportRootfsFileWithoutWake(
        root: String,
        path: String,
        outputStream: OutputStream,
        mounts: WorkspaceMountSelection,
    ) = exportRootfsFileInternal(root, path, outputStream, mounts, wakeIfPaused = false)

    // ---- WorkspaceBackend 生命周期与基础能力 ------------------------------------------------------

    override fun ensureWorkspace(root: String) = Unit

    override fun filesDir(root: String): File = localBackend.filesDir(root)

    override fun hasRootfs(root: String): Boolean = false

    override fun rootfsEnvironment(root: String): RootfsEnvironment? = null

    override fun workspaceExists(root: String): Boolean =
        targetProvider(root)?.let { sessions.exists(it.workspaceId) } ?: false

    override fun deleteWorkspace(root: String): Boolean {
        evictSessionCache(root)
        return localBackend.deleteWorkspace(root)
    }

    override fun cleanupAllTempDirs() = localBackend.cleanupAllTempDirs()

    override fun resolveLocalFile(root: String, path: String, area: WorkspaceStorageArea): File? = null

    override fun resolveRootfsFile(root: String, path: String, mounts: WorkspaceMountSelection): File? = null

    override fun installRootfs(root: String, url: String, onProgress: (RootfsInstallProgress) -> Unit) {
        throw UnsupportedOperationException("Cloud sandbox workspaces do not support local Linux rootfs installation")
    }

    override fun openShell(root: String, request: WorkspaceShellRequest): WorkspacePty {
        throw UnsupportedOperationException("Cloud sandbox workspaces do not support interactive PTY terminals")
    }

    override fun openSubprocess(root: String, request: WorkspaceSubprocessRequest): WorkspaceSubprocess {
        throw UnsupportedOperationException("Cloud sandbox workspaces do not support local subprocess execution")
    }

    override fun supportsPersistentPosixShell(root: String): Boolean = false

    override fun nonPosixRemoteShellLabel(root: String): String? = null

    // ---- FILES 区浏览与读取 -----------------------------------------------------------------------

    override fun listFiles(root: String, path: String, area: WorkspaceStorageArea): List<WorkspaceFileEntry> =
        listFilesInternal(root, path, area, wakeIfPaused = true)

    private fun listFilesInternal(
        root: String,
        path: String,
        area: WorkspaceStorageArea,
        wakeIfPaused: Boolean,
    ): List<WorkspaceFileEntry> {
        requireFilesArea(area)
        val rel = normalizeRelative(path)
        val target = requireTarget(root)
        if (!sessions.exists(target.workspaceId)) {
            if (rel.isEmpty()) return emptyList()
            throw SandboxNotCreatedException()
        }
        return withSandbox(
            target = target,
            createIfMissing = false,
            wakeIfPaused = wakeIfPaused,
            retryOnPaused = wakeIfPaused,
        ) { envd, workspaceDir ->
            val remoteDir = joinSandboxPath(workspaceDir, rel)
            val info = envd.statOrNull(remoteDir)
            if (info == null) {
                if (rel.isEmpty()) return@withSandbox emptyList()
                throw WorkspaceFileOperationException(
                    WorkspaceFileOperationException.FILE_NOT_FOUND,
                    "Path does not exist: $path",
                )
            }
            if (!info.isDirectory) {
                throw IllegalArgumentException("Path is not a directory: $path")
            }
            val entries = listSandboxDir(envd, remoteDir, relPrefix = rel)
            if (entries.size > config.maxListEntries) entries.take(config.maxListEntries) else entries
        }
    }

    override fun stat(root: String, path: String, area: WorkspaceStorageArea): WorkspacePathInfo =
        statInternal(root, path, area, wakeIfPaused = true)

    private fun statInternal(
        root: String,
        path: String,
        area: WorkspaceStorageArea,
        wakeIfPaused: Boolean,
    ): WorkspacePathInfo {
        if (area == WorkspaceStorageArea.LINUX) {
            return WorkspacePathInfo(path, exists = false, isDirectory = false, isFile = false, sizeBytes = 0L, updatedAt = 0L)
        }
        val rel = normalizeRelative(path)
        val displayPath = if (rel.isEmpty()) "." else rel
        val target = requireTarget(root)
        if (!sessions.exists(target.workspaceId)) {
            return WorkspacePathInfo(displayPath, exists = false, isDirectory = false, isFile = false, sizeBytes = 0L, updatedAt = 0L)
        }
        return withSandbox(
            target = target,
            createIfMissing = false,
            wakeIfPaused = wakeIfPaused,
            retryOnPaused = wakeIfPaused,
        ) { envd, workspaceDir ->
            val entry = envd.statOrNull(joinSandboxPath(workspaceDir, rel))
            if (entry == null) {
                WorkspacePathInfo(displayPath, exists = false, isDirectory = false, isFile = false, sizeBytes = 0L, updatedAt = 0L)
            } else {
                WorkspacePathInfo(
                    path = displayPath,
                    exists = true,
                    isDirectory = entry.isDirectory,
                    isFile = !entry.isDirectory,
                    sizeBytes = if (entry.isDirectory) 0L else entry.size,
                    updatedAt = entry.modifiedAt,
                )
            }
        }
    }

    override fun readText(root: String, path: String): String =
        readTextInternal(root, path, wakeIfPaused = true)

    private fun readTextInternal(
        root: String,
        path: String,
        wakeIfPaused: Boolean,
    ): String {
        val target = requireTarget(root)
        if (!sessions.exists(target.workspaceId)) throw SandboxNotCreatedException()
        return withSandbox(
            target = target,
            createIfMissing = false,
            wakeIfPaused = wakeIfPaused,
            retryOnPaused = wakeIfPaused,
        ) { envd, workspaceDir ->
            val rel = existingReadPath(envd, workspaceDir, path)
            val bytes = readBoundedSandboxFileBytes(envd, joinSandboxPath(workspaceDir, rel), config.maxReadBytes)
            bytes.toString(StandardCharsets.UTF_8)
        }
    }

    override fun readTextSnapshot(root: String, path: String, area: WorkspaceStorageArea): WorkspaceTextSnapshot =
        readTextSnapshotInternal(root, path, area, wakeIfPaused = true)

    private fun readTextSnapshotInternal(
        root: String,
        path: String,
        area: WorkspaceStorageArea,
        wakeIfPaused: Boolean,
    ): WorkspaceTextSnapshot {
        requireFilesArea(area)
        val target = requireTarget(root)
        if (!sessions.exists(target.workspaceId)) throw SandboxNotCreatedException()
        return withRootLock(root) {
            withSandbox(
                target = target,
                createIfMissing = false,
                wakeIfPaused = wakeIfPaused,
                retryOnPaused = wakeIfPaused,
            ) { envd, workspaceDir ->
                val rel = existingReadPath(envd, workspaceDir, path)
                val bytes = readBoundedSandboxFileBytes(envd, joinSandboxPath(workspaceDir, rel), config.maxReadBytes)
                WorkspaceTextSnapshot(WorkspaceSourceText(bytes).content, workspaceRevision(bytes))
            }
        }
    }

    override fun checkFileChanged(
        root: String,
        path: String,
        expectedRevision: String,
        area: WorkspaceStorageArea,
    ): WorkspaceTextSnapshot? {
        requireFilesArea(area)
        val target = requireTarget(root)
        if (!sessions.exists(target.workspaceId)) return null
        val maxBytes = maxOf(config.maxReadBytes, config.maxWriteBytes)
        return try {
            // 编辑器轮询绝不唤醒 PAUSED 沙箱，避免打开编辑页导致持续计费
            withSandbox(
                target = target,
                createIfMissing = false,
                wakeIfPaused = false,
                retryOnPaused = false,
            ) { envd, workspaceDir ->
                val rel = normalizeRelative(path)
                val bytes = try {
                    readBoundedSandboxFileBytes(envd, joinSandboxPath(workspaceDir, rel), maxBytes)
                } catch (e: WorkspaceFileOperationException) {
                    when (e.code) {
                        WorkspaceFileOperationException.FILE_NOT_FOUND,
                        WorkspaceFileOperationException.FILE_NOT_FILE,
                        WorkspaceFileOperationException.CONTENT_TOO_LARGE,
                        -> return@withSandbox null
                        else -> throw e
                    }
                }
                val actualRev = workspaceRevision(bytes)
                if (actualRev == expectedRevision) return@withSandbox null
                try {
                    WorkspaceTextSnapshot(WorkspaceSourceText(bytes).content, actualRev)
                } catch (e: WorkspaceFileOperationException) {
                    when (e.code) {
                        WorkspaceFileOperationException.FILE_NOT_UTF8,
                        WorkspaceFileOperationException.FILE_NOT_TEXT,
                        -> null
                        else -> throw e
                    }
                }
            }
        } catch (_: SandboxNotCreatedException) {
            null
        } catch (_: SandboxPausedException) {
            null
        }
    }

    override fun fileSize(root: String, path: String, area: WorkspaceStorageArea): Long {
        requireFilesArea(area)
        val rel = normalizeRelative(path)
        val target = requireTarget(root)
        if (!sessions.exists(target.workspaceId)) throw SandboxNotCreatedException()
        return withSandbox(
            target = target,
            createIfMissing = false,
            wakeIfPaused = true,
            retryOnPaused = true,
        ) { envd, workspaceDir ->
            val entry = envd.statOrNull(joinSandboxPath(workspaceDir, rel))
                ?: throw WorkspaceFileOperationException(
                    WorkspaceFileOperationException.FILE_NOT_FOUND,
                    "File does not exist: $path",
                )
            require(!entry.isDirectory) { "Path is not a file: $path" }
            entry.size
        }
    }

    override fun exportFile(root: String, path: String, area: WorkspaceStorageArea, outputStream: OutputStream) =
        exportFileInternal(root, path, area, outputStream, wakeIfPaused = true)

    private fun exportFileInternal(
        root: String,
        path: String,
        area: WorkspaceStorageArea,
        outputStream: OutputStream,
        wakeIfPaused: Boolean,
    ) {
        requireFilesArea(area)
        val rel = normalizeRelative(path)
        val target = requireTarget(root)
        outputStream.use { out ->
            if (!sessions.exists(target.workspaceId)) throw SandboxNotCreatedException()
            withSandbox(
                target = target,
                operationMillis = FILE_TRANSFER_TIMEOUT_MS,
                createIfMissing = false,
                wakeIfPaused = wakeIfPaused,
                retryOnPaused = false,
            ) { envd, workspaceDir ->
                val remotePath = joinSandboxPath(workspaceDir, rel)
                val entry = envd.statOrNull(remotePath)
                    ?: throw WorkspaceFileOperationException(
                        WorkspaceFileOperationException.FILE_NOT_FOUND,
                        "File does not exist: $path",
                    )
                require(!entry.isDirectory) { "Path is not a file: $path" }
                envd.download(remotePath, out)
            }
        }
    }

    // ---- FILES 区原子写入与创建（触发懒创建） ------------------------------------------------------

    override fun writeTextWithRevision(
        root: String,
        path: String,
        text: String,
        expectedRevision: String,
        guard: WorkspaceTextWriteGuard?,
    ): WorkspaceTextWriteResult {
        validateWorkspaceRevision(expectedRevision)
        val target = requireTarget(root)
        return withRootLock(root) {
            val rel = normalizeRelative(path)
            if (rel.isEmpty()) {
                throw WorkspaceFileOperationException(
                    WorkspaceFileOperationException.INVALID_PATH,
                    "Invalid file path",
                )
            }
            if (!sessions.exists(target.workspaceId)) {
                throw WorkspaceFileRevisionConflictException()
            }
            withSandbox(
                target = target,
                createIfMissing = false,
                wakeIfPaused = true,
                retryOnPaused = false,
            ) { envd, workspaceDir ->
                val remotePath = joinSandboxPath(workspaceDir, rel)
                val maxBytes = maxOf(config.maxReadBytes, config.maxWriteBytes)
                val oldBytes = try {
                    readBoundedSandboxFileBytes(envd, remotePath, maxBytes)
                } catch (e: WorkspaceFileOperationException) {
                    if (
                        e.code == WorkspaceFileOperationException.FILE_NOT_FOUND ||
                        e.code == WorkspaceFileOperationException.FILE_NOT_FILE ||
                        e.code == WorkspaceFileOperationException.CONTENT_TOO_LARGE
                    ) {
                        throw WorkspaceFileRevisionConflictException()
                    }
                    throw e
                }
                if (workspaceRevision(oldBytes) != expectedRevision) {
                    throw WorkspaceFileRevisionConflictException()
                }
                val original = WorkspaceSourceText(oldBytes)
                if (text == original.content) {
                    val info = envd.statOrNull(remotePath)
                    WorkspaceTextWriteResult(
                        entry = WorkspaceFileEntry(
                            path = rel,
                            name = rel.substringAfterLast('/'),
                            isDirectory = false,
                            sizeBytes = info?.size ?: oldBytes.size.toLong(),
                            updatedAt = info?.modifiedAt ?: 0L,
                        ),
                        revision = expectedRevision,
                    )
                } else {
                    val encoded = original.encode(text, config.maxWriteBytes)
                    val newRevision = workspaceRevision(encoded)
                    guard?.validate()
                    guard?.beforeWrite(null, oldBytes, encoded)
                    val written = atomicWriteMapped(
                        envd = envd,
                        bytes = encoded,
                        options = EnvdAtomicWriteOptions(
                            targetPath = remotePath,
                            allowedRoot = workspaceDir,
                            overwrite = true,
                            expectedRevision = expectedRevision,
                            createMissingParents = false,
                        ),
                    )
                    guard?.written()
                    WorkspaceTextWriteResult(
                        entry = WorkspaceFileEntry(
                            path = rel,
                            name = rel.substringAfterLast('/'),
                            isDirectory = false,
                            sizeBytes = written.sizeBytes,
                            updatedAt = written.modifiedAt,
                        ),
                        revision = written.revision ?: newRevision,
                    )
                }
            }
        }
    }

    override fun mkdir(root: String, path: String, area: WorkspaceStorageArea): WorkspaceFileEntry {
        requireFilesArea(area)
        val rel = normalizeRelative(path)
        require(rel.isNotEmpty()) { "Refusing to recreate workspace root" }
        val target = requireTarget(root)
        return withRootLock(root) {
            withSandbox(
                target = target,
                createIfMissing = true,
                wakeIfPaused = true,
                retryOnPaused = false,
            ) { envd, workspaceDir ->
                val remotePath = joinSandboxPath(workspaceDir, rel)
                val res = envd.exec(
                    args = listOf("/bin/sh", "-c", MKDIR_P_SCRIPT, "sh", workspaceDir, remotePath),
                    timeoutMillis = DEFAULT_OP_TIMEOUT_MS,
                )
                val mtime = handleMkdirResult(res, path, strictCreate = false)
                WorkspaceFileEntry(
                    path = rel,
                    name = rel.substringAfterLast('/'),
                    isDirectory = true,
                    sizeBytes = 0L,
                    updatedAt = mtime,
                )
            }
        }
    }

    override fun createFile(root: String, path: String, text: String): WorkspaceFileEntry =
        withRootLock(root) {
            val segments = workspaceCreationSegments(path)
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            if (bytes.size.toLong() > config.maxWriteBytes) {
                throw WorkspaceFileOperationException(
                    WorkspaceFileOperationException.CONTENT_TOO_LARGE,
                    "Text content is too large",
                )
            }
            val target = requireTarget(root)
            withSandbox(
                target = target,
                createIfMissing = true,
                wakeIfPaused = true,
                retryOnPaused = false,
            ) { envd, workspaceDir ->
                val rel = segments.joinToString("/")
                val remotePath = joinSandboxPath(workspaceDir, rel)
                val parentRel = segments.dropLast(1).joinToString("/")
                if (parentRel.isEmpty()) {
                    ensureWorkspaceRootDir(envd, workspaceDir)
                } else {
                    verifyStrictCreateParent(envd, workspaceDir, joinSandboxPath(workspaceDir, parentRel), remotePath)
                }
                val written = atomicWriteMapped(
                    envd = envd,
                    bytes = bytes,
                    options = EnvdAtomicWriteOptions(
                        targetPath = remotePath,
                        allowedRoot = workspaceDir,
                        overwrite = false,
                        createMissingParents = false,
                        rejectSymlinkParents = true,
                    ),
                )
                WorkspaceFileEntry(
                    path = rel,
                    name = segments.last(),
                    isDirectory = false,
                    sizeBytes = written.sizeBytes,
                    updatedAt = written.modifiedAt,
                )
            }
        }

    override fun createDirectory(root: String, path: String): WorkspaceFileEntry =
        createDirectory(root, path, WorkspaceStorageArea.FILES)

    override fun createDirectory(root: String, path: String, area: WorkspaceStorageArea): WorkspaceFileEntry {
        requireFilesArea(area)
        return withRootLock(root) {
            val segments = workspaceCreationSegments(path)
            val rel = segments.joinToString("/")
            val target = requireTarget(root)
            withSandbox(
                target = target,
                createIfMissing = true,
                wakeIfPaused = true,
                retryOnPaused = false,
            ) { envd, workspaceDir ->
                val remotePath = joinSandboxPath(workspaceDir, rel)
                val ensureRoot = (segments.size == 1).toString()
                val res = envd.exec(
                    args = listOf("/bin/sh", "-c", STRICT_MKDIR_SCRIPT, "sh", workspaceDir, remotePath, ensureRoot),
                    timeoutMillis = DEFAULT_OP_TIMEOUT_MS,
                )
                val mtime = handleMkdirResult(res, path, strictCreate = true)
                WorkspaceFileEntry(
                    path = rel,
                    name = segments.last(),
                    isDirectory = true,
                    sizeBytes = 0L,
                    updatedAt = mtime,
                )
            }
        }
    }

    override fun writeText(root: String, path: String, text: String, overwrite: Boolean): WorkspaceFileEntry {
        if (!overwrite) return createFile(root, path, text)
        return withRootLock(root) {
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            require(bytes.size.toLong() <= config.maxWriteBytes) {
                "Content is too large to write: ${bytes.size} bytes"
            }
            val rel = normalizeRelative(path)
            require(rel.isNotEmpty()) { "Refusing to write workspace root" }
            val target = requireTarget(root)
            withSandbox(
                target = target,
                createIfMissing = true,
                wakeIfPaused = true,
                retryOnPaused = false,
            ) { envd, workspaceDir ->
                val remotePath = joinSandboxPath(workspaceDir, rel)
                val written = atomicWriteMapped(
                    envd = envd,
                    bytes = bytes,
                    options = EnvdAtomicWriteOptions(
                        targetPath = remotePath,
                        allowedRoot = workspaceDir,
                        overwrite = true,
                        createMissingParents = true,
                    ),
                )
                WorkspaceFileEntry(
                    path = rel,
                    name = rel.substringAfterLast('/'),
                    isDirectory = false,
                    sizeBytes = written.sizeBytes,
                    updatedAt = written.modifiedAt,
                )
            }
        }
    }

    // ---- 导入、归档与解压 -------------------------------------------------------------------------

    override fun importFile(
        root: String,
        destinationPath: String,
        area: WorkspaceStorageArea,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry {
        requireFilesArea(area)
        val destRel = normalizeRelative(destinationPath)
        val baseName = WorkspaceNames.sanitize(fileName.trim().ifEmpty { "file" })
        val target = requireTarget(root)
        return inputStream.use { stream ->
            withRootLock(root) {
                withSandbox(
                    target = target,
                    operationMillis = FILE_TRANSFER_TIMEOUT_MS,
                    createIfMissing = true,
                    wakeIfPaused = true,
                    retryOnPaused = false,
                ) { envd, workspaceDir ->
                    ensureSandboxDir(envd, workspaceDir, destRel)
                    val rel = findAvailableName(envd, workspaceDir, destRel, baseName, isDirectory = false)
                    val remotePath = joinSandboxPath(workspaceDir, rel)
                    val written = atomicWriteStreamMapped(
                        envd = envd,
                        content = inputStreamRequestBody(stream),
                        options = EnvdAtomicWriteOptions(
                            targetPath = remotePath,
                            allowedRoot = workspaceDir,
                            overwrite = false,
                            createMissingParents = false,
                            timeoutMillis = FILE_TRANSFER_TIMEOUT_MS,
                        ),
                    )
                    WorkspaceFileEntry(
                        path = rel,
                        name = rel.substringAfterLast('/'),
                        isDirectory = false,
                        sizeBytes = written.sizeBytes,
                        updatedAt = written.modifiedAt,
                    )
                }
            }
        }
    }

    override suspend fun importFolder(
        root: String,
        destinationPath: String,
        area: WorkspaceStorageArea,
        treeRoot: WorkspaceImportNode,
    ): WorkspaceImportResult = withContext(Dispatchers.IO) {
        requireFilesArea(area)
        val job = coroutineContext[Job]
        val target = requireTarget(root)
        withSuspendingRootLock(root) {
            val stageDir = Files.createTempDirectory(localTempRoot.apply { mkdirs() }.toPath(), "sandbox-import-").toFile()
            try {
                val res = WorkspaceTreeImporter(WorkspaceFileSystem()).import(stageDir, "", treeRoot)
                val stagedFolder = File(stageDir, res.rootName)
                withSandbox(
                    target = target,
                    operationMillis = FILE_TRANSFER_TIMEOUT_MS,
                    createIfMissing = true,
                    wakeIfPaused = true,
                    retryOnPaused = false,
                ) { envd, workspaceDir ->
                    val destRel = normalizeRelative(destinationPath)
                    ensureSandboxDir(envd, workspaceDir, destRel)
                    val folderRel = findAvailableName(envd, workspaceDir, destRel, res.rootName, isDirectory = true)
                    val folderRemote = joinSandboxPath(workspaceDir, folderRel)
                    ensureSandboxDir(envd, workspaceDir, folderRel)
                    try {
                        uploadLocalTree(envd, stagedFolder, workspaceDir, folderRel, job)
                    } catch (t: Throwable) {
                        runCatching { envd.remove(folderRemote) }
                        throw t
                    }
                    res.copy(rootName = folderRel.substringAfterLast('/'))
                }
            } finally {
                stageDir.deleteRecursively()
            }
        }
    }

    override suspend fun exportArchive(
        root: String,
        paths: List<String>,
        area: WorkspaceStorageArea,
        outputStream: OutputStream,
    ): WorkspaceArchiveResult = withContext(Dispatchers.IO) {
        requireFilesArea(area)
        val job = coroutineContext[Job]
        val target = requireTarget(root)
        outputStream.use { raw ->
            coroutineContext.ensureActive()
            require(paths.isNotEmpty()) { "Nothing selected to archive" }
            if (!sessions.exists(target.workspaceId)) throw SandboxNotCreatedException()
            val normalized = paths.map { rel ->
                val clean = normalizeRelative(rel)
                require(clean.isNotEmpty()) { "Refusing to archive workspace root" }
                clean
            }.distinct().sortedBy { it.length }

            val selected = mutableListOf<String>()
            for (p in normalized) {
                if (selected.none { p == it || p.startsWith("$it/") }) {
                    selected += p
                }
            }
            val base = selected.map { it.substringBeforeLast('/', "") }
                .reduce { acc, parent -> commonParent(acc, parent) }

            withSandbox(
                target = target,
                operationMillis = FILE_TRANSFER_TIMEOUT_MS,
                createIfMissing = false,
                wakeIfPaused = true,
                retryOnPaused = false,
            ) { envd, workspaceDir ->
                var files = 0
                var dirs = 0
                ZipOutputStream(BufferedOutputStream(raw)).use { zip ->
                    fun addEntry(rel: String) {
                        if (job?.isActive == false) throw CancellationException()
                        val remoteItem = joinSandboxPath(workspaceDir, rel)
                        val info = envd.statOrNull(remoteItem)
                            ?: throw WorkspaceFileOperationException(
                                WorkspaceFileOperationException.FILE_NOT_FOUND,
                                "Path does not exist: $rel",
                            )
                        if (info.isSymlink) {
                            throw WorkspaceFileOperationException(
                                WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED,
                                "Symbolic links cannot be archived: $rel",
                            )
                        }
                        val entryRel = if (base.isEmpty()) rel else rel.removePrefix("$base/")
                        if (info.isDirectory) {
                            dirs++
                            zip.putNextEntry(ZipEntry("$entryRel/"))
                            zip.closeEntry()
                            val children = listRawChildren(envd, remoteItem)
                                .filter { !it.isSymlink }
                                .sortedBy { it.name }
                            for (child in children) {
                                addEntry("$rel/${child.name}")
                            }
                        } else {
                            files++
                            zip.putNextEntry(ZipEntry(entryRel))
                            envd.download(remoteItem, zip)
                            zip.closeEntry()
                        }
                    }
                    for (item in selected) {
                        addEntry(item)
                    }
                }
                WorkspaceArchiveResult(fileCount = files, directoryCount = dirs)
            }
        }
    }

    override suspend fun extractArchive(
        root: String,
        path: String,
        area: WorkspaceStorageArea,
        password: CharArray?,
        nameEncoding: String?,
        onProgress: (WorkspaceExtractProgress) -> Unit,
    ): WorkspaceExtractResult = withContext(Dispatchers.IO) {
        requireFilesArea(area)
        val job = coroutineContext[Job]
        val target = requireTarget(root)
        withSuspendingRootLock(root) {
            val rel = normalizeRelative(path)
            require(rel.isNotEmpty()) { "Archive path is required" }
            if (!sessions.exists(target.workspaceId)) throw SandboxNotCreatedException()
            val stageDir = Files.createTempDirectory(localTempRoot.apply { mkdirs() }.toPath(), "sandbox-extract-").toFile()
            try {
                val archiveName = rel.substringAfterLast('/')
                val stageFiles = File(stageDir, "files").apply { mkdirs() }
                val stageTmp = File(stageDir, "tmp").apply { mkdirs() }
                val localArchive = File(stageFiles, archiveName)
                withSandbox(
                    target = target,
                    operationMillis = FILE_TRANSFER_TIMEOUT_MS,
                    createIfMissing = false,
                    wakeIfPaused = true,
                    retryOnPaused = false,
                ) { envd, workspaceDir ->
                    val remoteArchive = joinSandboxPath(workspaceDir, rel)
                    val info = envd.statOrNull(remoteArchive)
                        ?: throw WorkspaceFileOperationException(
                            WorkspaceFileOperationException.FILE_NOT_FOUND,
                            "Archive not found: $path",
                        )
                    require(!info.isDirectory) { "Not a file: $path" }
                    localArchive.outputStream().use { out -> envd.download(remoteArchive, out) }
                }
                val extractor = WorkspaceArchiveExtractor()
                val result = extractor.extract(stageFiles, stageTmp, archiveName, password, nameEncoding, onProgress)
                localArchive.delete()

                val targetParentRel = rel.substringBeforeLast('/', "")
                withSandbox(
                    target = target,
                    operationMillis = FILE_TRANSFER_TIMEOUT_MS,
                    createIfMissing = false,
                    wakeIfPaused = true,
                    retryOnPaused = false,
                ) { envd, workspaceDir ->
                    val extractedRoot = File(stageFiles, result.path)
                    val remoteDestRel = findAvailableName(
                        envd,
                        workspaceDir,
                        targetParentRel,
                        result.name,
                        isDirectory = result.isDirectory,
                    )
                    if (result.isDirectory) {
                        ensureSandboxDir(envd, workspaceDir, remoteDestRel)
                        uploadLocalTree(envd, extractedRoot, workspaceDir, remoteDestRel, job)
                    } else {
                        uploadLocalFile(envd, extractedRoot, workspaceDir, remoteDestRel)
                    }
                    result.copy(path = remoteDestRel, name = remoteDestRel.substringAfterLast('/'))
                }
            } finally {
                stageDir.deleteRecursively()
            }
        }
    }

    // ---- Agent rootfs* 工具接口 -------------------------------------------------------------------

    override fun rootfsFileSize(root: String, path: String, mounts: WorkspaceMountSelection): Long {
        return when (val route = classifyLocalMount(path, mounts)) {
            is LocalMountRoute.Rejected -> throw IllegalArgumentException(route.message)
            is LocalMountRoute.PhoneLocalReadOnly ->
                localBackend.rootfsFileSize(root, route.cleanGuest, remoteLocalMountSelection(mounts))
            is LocalMountRoute.ProceedSandbox -> {
                val target = requireTarget(root)
                if (!sessions.exists(target.workspaceId)) throw SandboxNotCreatedException()
                withSandbox(target = target, createIfMissing = false, wakeIfPaused = true) { envd, workspaceDir ->
                    val resolved = resolveSandboxRootfsPath(workspaceDir, route.cleanGuest, path, mounts)
                    if (resolved.scoped) verifyScopedPath(envd, resolved.allowedRoot, resolved.remotePath, isStat = false)
                    val info = envd.statOrNull(resolved.remotePath)
                        ?: throw IllegalArgumentException("File does not exist: $path")
                    if (resolved.scoped && info.isSymlink) {
                        throw IllegalArgumentException("Symbolic link is not allowed inside scoped directory: $path")
                    }
                    require(!info.isDirectory) { "Path is not a file: $path" }
                    info.size
                }
            }
        }
    }

    override fun exportRootfsFile(root: String, path: String, outputStream: OutputStream, mounts: WorkspaceMountSelection) =
        exportRootfsFileInternal(root, path, outputStream, mounts, wakeIfPaused = true)

    private fun exportRootfsFileInternal(
        root: String,
        path: String,
        outputStream: OutputStream,
        mounts: WorkspaceMountSelection,
        wakeIfPaused: Boolean,
    ) {
        when (val route = classifyLocalMount(path, mounts)) {
            is LocalMountRoute.Rejected -> throw IllegalArgumentException(route.message)
            is LocalMountRoute.PhoneLocalReadOnly ->
                localBackend.exportRootfsFile(root, route.cleanGuest, outputStream, remoteLocalMountSelection(mounts))
            is LocalMountRoute.ProceedSandbox -> outputStream.use { out ->
                val target = requireTarget(root)
                if (!sessions.exists(target.workspaceId)) throw SandboxNotCreatedException()
                withSandbox(
                    target = target,
                    operationMillis = FILE_TRANSFER_TIMEOUT_MS,
                    createIfMissing = false,
                    wakeIfPaused = wakeIfPaused,
                    retryOnPaused = false,
                ) { envd, workspaceDir ->
                    val resolved = resolveSandboxRootfsPath(workspaceDir, route.cleanGuest, path, mounts)
                    if (resolved.scoped) verifyScopedPath(envd, resolved.allowedRoot, resolved.remotePath, isStat = false)
                    val info = envd.statOrNull(resolved.remotePath)
                        ?: throw IllegalArgumentException("File does not exist: $path")
                    if (resolved.scoped && info.isSymlink) {
                        throw IllegalArgumentException("Symbolic link is not allowed inside scoped directory: $path")
                    }
                    require(!info.isDirectory) { "Path is not a file: $path" }
                    envd.download(resolved.remotePath, out)
                }
            }
        }
    }

    override fun <T> readRootfsFileBounded(
        root: String,
        path: String,
        maxBytes: Long,
        mounts: WorkspaceMountSelection,
        read: (InputStream) -> T,
    ): T = readRootfsFileBoundedInternal(root, path, maxBytes, mounts, wakeIfPaused = true, read = read)

    private fun <T> readRootfsFileBoundedInternal(
        root: String,
        path: String,
        maxBytes: Long,
        mounts: WorkspaceMountSelection,
        wakeIfPaused: Boolean,
        read: (InputStream) -> T,
    ): T {
        return when (val route = classifyLocalMount(path, mounts)) {
            is LocalMountRoute.Rejected -> throw IllegalArgumentException(route.message)
            is LocalMountRoute.PhoneLocalReadOnly ->
                localBackend.readRootfsFileBounded(root, route.cleanGuest, maxBytes, remoteLocalMountSelection(mounts), read)
            is LocalMountRoute.ProceedSandbox -> {
                val target = requireTarget(root)
                if (!sessions.exists(target.workspaceId)) throw SandboxNotCreatedException()
                withSandbox(
                    target = target,
                    operationMillis = FILE_TRANSFER_TIMEOUT_MS,
                    createIfMissing = false,
                    wakeIfPaused = wakeIfPaused,
                    retryOnPaused = false,
                ) { envd, workspaceDir ->
                    val resolved = resolveSandboxRootfsPath(workspaceDir, route.cleanGuest, path, mounts)
                    if (resolved.scoped) verifyScopedPath(envd, resolved.allowedRoot, resolved.remotePath, isStat = false)
                    val info = envd.statOrNull(resolved.remotePath)
                        ?: throw IllegalArgumentException("File does not exist: $path")
                    if (resolved.scoped && info.isSymlink) {
                        throw IllegalArgumentException("Symbolic link is not allowed inside scoped directory: $path")
                    }
                    require(!info.isDirectory) { "Path is not a file: $path" }
                    if (info.size > maxBytes) throw WorkspaceFileReadLimitExceededException(maxBytes + 1)
                    envd.downloadBounded(resolved.remotePath, maxBytes, read)
                }
            }
        }
    }

    override fun rootfsStat(root: String, path: String, mounts: WorkspaceMountSelection): WorkspacePathInfo =
        rootfsStatInternal(root, path, mounts, wakeIfPaused = true)

    private fun rootfsStatInternal(
        root: String,
        path: String,
        mounts: WorkspaceMountSelection,
        wakeIfPaused: Boolean,
    ): WorkspacePathInfo {
        return when (val route = classifyLocalMount(path, mounts)) {
            is LocalMountRoute.Rejected -> throw IllegalArgumentException(route.message)
            is LocalMountRoute.PhoneLocalReadOnly ->
                localBackend.rootfsStat(root, route.cleanGuest, remoteLocalMountSelection(mounts))
            is LocalMountRoute.ProceedSandbox -> {
                val target = requireTarget(root)
                if (!sessions.exists(target.workspaceId)) {
                    return WorkspacePathInfo(path, exists = false, isDirectory = false, isFile = false, sizeBytes = 0L, updatedAt = 0L)
                }
                withSandbox(
                    target = target,
                    createIfMissing = false,
                    wakeIfPaused = wakeIfPaused,
                    retryOnPaused = wakeIfPaused,
                ) { envd, workspaceDir ->
                    val resolved = resolveSandboxRootfsPath(workspaceDir, route.cleanGuest, path, mounts)
                    if (resolved.scoped) verifyScopedPath(envd, resolved.allowedRoot, resolved.remotePath, isStat = true)
                    val info = envd.statOrNull(resolved.remotePath)
                    if (info == null) {
                        WorkspacePathInfo(path, exists = false, isDirectory = false, isFile = false, sizeBytes = 0L, updatedAt = 0L)
                    } else {
                        if (resolved.scoped && info.isSymlink) {
                            throw IllegalArgumentException("Symbolic link is not allowed inside scoped directory: $path")
                        }
                        WorkspacePathInfo(
                            path = path,
                            exists = true,
                            isDirectory = info.isDirectory,
                            isFile = !info.isDirectory,
                            sizeBytes = if (info.isDirectory) 0L else info.size,
                            updatedAt = info.modifiedAt,
                        )
                    }
                }
            }
        }
    }

    override fun listRootfs(root: String, path: String, mounts: WorkspaceMountSelection): List<WorkspaceFileEntry> =
        listRootfsInternal(root, path, mounts, wakeIfPaused = true)

    private fun listRootfsInternal(
        root: String,
        path: String,
        mounts: WorkspaceMountSelection,
        wakeIfPaused: Boolean,
    ): List<WorkspaceFileEntry> {
        return when (val route = classifyLocalMount(path, mounts)) {
            is LocalMountRoute.Rejected -> throw IllegalArgumentException(route.message)
            is LocalMountRoute.PhoneLocalReadOnly ->
                localBackend.listRootfs(root, route.cleanGuest, remoteLocalMountSelection(mounts))
            is LocalMountRoute.ProceedSandbox -> {
                val target = requireTarget(root)
                val workspaceDir = workspaceDirOf(target)
                val resolved = resolveSandboxRootfsPath(workspaceDir, route.cleanGuest, path, mounts)
                if (!sessions.exists(target.workspaceId)) {
                    if (!resolved.scoped && resolved.remotePath == workspaceDir) return emptyList()
                    throw SandboxNotCreatedException()
                }
                withSandbox(
                    target = target,
                    createIfMissing = false,
                    wakeIfPaused = wakeIfPaused,
                    retryOnPaused = wakeIfPaused,
                ) { envd, _ ->
                    if (resolved.scoped) verifyScopedPath(envd, resolved.allowedRoot, resolved.remotePath, isStat = false)
                    val info = envd.statOrNull(resolved.remotePath)
                    if (info == null) {
                        if (!resolved.scoped && resolved.remotePath == workspaceDir) return@withSandbox emptyList()
                        throw IllegalArgumentException("Directory does not exist: $path")
                    }
                    if (resolved.scoped && info.isSymlink) {
                        throw IllegalArgumentException("Symbolic link is not allowed inside scoped directory: $path")
                    }
                    require(info.isDirectory) { "Path is not a directory: $path" }
                    val prefix = path.replace('\\', '/').trimEnd('/').ifBlank { "" }
                    listSandboxDir(envd, resolved.remotePath, relPrefix = "", skipSymlinks = resolved.scoped).map { entry ->
                        val abs = if (prefix.isEmpty() || prefix == "/") "/${entry.name}" else "$prefix/${entry.name}"
                        entry.copy(path = abs)
                    }
                }
            }
        }
    }

    override fun writeRootfsText(
        root: String,
        path: String,
        text: String,
        overwrite: Boolean,
        mounts: WorkspaceMountSelection,
        createMissingParents: Boolean,
    ): WorkspaceFileEntry {
        val cleanGuest = when (val route = classifyLocalMount(path, mounts)) {
            is LocalMountRoute.Rejected -> throw IllegalArgumentException(route.message)
            is LocalMountRoute.PhoneLocalReadOnly ->
                throw IllegalArgumentException("Phone-local mount is read-only on cloud sandbox workspaces: $path")
            is LocalMountRoute.ProceedSandbox -> route.cleanGuest
        }
        return withRootLock(root) {
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            if (bytes.size.toLong() > config.maxWriteBytes) {
                if (!overwrite) {
                    throw WorkspaceFileOperationException(
                        WorkspaceFileOperationException.CONTENT_TOO_LARGE,
                        "Text content is too large",
                    )
                }
                throw IllegalArgumentException("Content is too large to write: ${bytes.size} bytes")
            }
            val target = requireTarget(root)
            withSandbox(
                target = target,
                createIfMissing = true,
                wakeIfPaused = true,
                retryOnPaused = false,
            ) { envd, workspaceDir ->
                val resolved = resolveSandboxRootfsPath(workspaceDir, cleanGuest, path, mounts)
                require(resolved.remotePath != "/" && resolved.remotePath != workspaceDir) {
                    "Refusing to write workspace root: $path"
                }
                if (resolved.scoped) {
                    verifyScopedRootExists(envd, resolved.allowedRoot)
                }
                val written = atomicWriteMapped(
                    envd = envd,
                    bytes = bytes,
                    options = EnvdAtomicWriteOptions(
                        targetPath = resolved.remotePath,
                        allowedRoot = resolved.allowedRoot,
                        overwrite = overwrite,
                        createMissingParents = if (overwrite) true else createMissingParents,
                        rejectSymlinkParents = resolved.scoped || !overwrite,
                    ),
                )
                val normalizedDisplay = path.replace('\\', '/').trimEnd('/')
                WorkspaceFileEntry(
                    path = path,
                    name = normalizedDisplay.substringAfterLast('/').ifBlank { "/" },
                    isDirectory = false,
                    sizeBytes = written.sizeBytes,
                    updatedAt = written.modifiedAt,
                )
            }
        }
    }

    override fun deleteRootfsFile(root: String, path: String, mounts: WorkspaceMountSelection): Boolean {
        val cleanGuest = when (val route = classifyLocalMount(path, mounts)) {
            is LocalMountRoute.Rejected -> throw IllegalArgumentException(route.message)
            is LocalMountRoute.PhoneLocalReadOnly ->
                throw IllegalArgumentException("Phone-local mount is read-only on cloud sandbox workspaces: $path")
            is LocalMountRoute.ProceedSandbox -> route.cleanGuest
        }
        val target = requireTarget(root)
        if (!sessions.exists(target.workspaceId)) return false
        return withRootLock(root) {
            withSandbox(
                target = target,
                createIfMissing = false,
                wakeIfPaused = true,
                retryOnPaused = false,
            ) { envd, workspaceDir ->
                val resolved = resolveSandboxRootfsPath(workspaceDir, cleanGuest, path, mounts)
                require(resolved.remotePath != "/" && resolved.remotePath != workspaceDir) {
                    "Refusing to delete workspace root: $path"
                }
                val res = envd.exec(
                    args = listOf(
                        "/bin/sh",
                        "-c",
                        DELETE_FILE_ONLY_SCRIPT,
                        "sh",
                        resolved.allowedRoot,
                        resolved.remotePath,
                        resolved.scoped.toString(),
                    ),
                    timeoutMillis = DEFAULT_OP_TIMEOUT_MS,
                )
                when (res.exitCode) {
                    0 -> true
                    EXIT_NOT_FOUND -> false
                    EXIT_IS_DIR -> throw IllegalArgumentException("Refusing to delete directory via deleteRootfsFile: $path")
                    EXIT_ESCAPE -> throw IllegalArgumentException("Path escapes allowed root: $path")
                    EXIT_SYMLINK -> throw IllegalArgumentException("Symbolic link is not allowed inside scoped directory: $path")
                    else -> throw SandboxException(
                        "Failed to delete $path (exit ${res.exitCode})" +
                            res.stderr.trim().takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty(),
                    )
                }
            }
        }
    }

    // ---- 删除、移动、复制、跨区传输与搜索 ---------------------------------------------------------

    override fun deleteFile(root: String, path: String, recursive: Boolean, area: WorkspaceStorageArea): Boolean {
        if (area == WorkspaceStorageArea.LINUX) return false
        val rel = normalizeRelative(path)
        require(rel.isNotEmpty()) { "Refusing to delete workspace root" }
        val target = requireTarget(root)
        if (!sessions.exists(target.workspaceId)) return false
        return withRootLock(root) {
            withSandbox(
                target = target,
                createIfMissing = false,
                wakeIfPaused = true,
                retryOnPaused = false,
            ) { envd, workspaceDir ->
                val remotePath = joinSandboxPath(workspaceDir, rel)
                val res = envd.exec(
                    args = listOf(
                        "/bin/sh",
                        "-c",
                        DELETE_ENTRY_SCRIPT,
                        "sh",
                        workspaceDir,
                        remotePath,
                        recursive.toString(),
                    ),
                    timeoutMillis = DEFAULT_OP_TIMEOUT_MS,
                )
                when (res.exitCode) {
                    0 -> true
                    EXIT_NOT_FOUND -> false
                    EXIT_IS_DIR -> throw IllegalArgumentException("Directory delete requires recursive = true")
                    EXIT_ESCAPE -> throw WorkspaceFileOperationException(
                        WorkspaceFileOperationException.INVALID_PATH,
                        "Path escapes workspace root: $path",
                    )
                    else -> throw SandboxException(
                        "Failed to delete $path (exit ${res.exitCode})" +
                            res.stderr.trim().takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty(),
                    )
                }
            }
        }
    }

    override suspend fun deleteFiles(
        root: String,
        paths: List<String>,
        area: WorkspaceStorageArea,
    ): WorkspaceDeleteResult = withContext(Dispatchers.IO) {
        requireFilesArea(area)
        withSuspendingRootLock(root) {
            coroutineContext.ensureActive()
            require(paths.isNotEmpty()) { "Nothing selected to delete" }
            val normalized = paths.map { rel ->
                val clean = normalizeRelative(rel)
                require(clean.isNotEmpty()) { "Refusing to delete workspace root" }
                clean
            }.distinct().sortedBy { it.length }

            val deduplicated = mutableListOf<String>()
            for (p in normalized) {
                if (deduplicated.none { p == it || p.startsWith("$it/") }) {
                    deduplicated += p
                }
            }

            val target = requireTarget(root)
            if (!sessions.exists(target.workspaceId)) {
                return@withSuspendingRootLock WorkspaceDeleteResult(deletedPaths = deduplicated, failures = emptyList())
            }
            val job = coroutineContext[Job]
            withSandbox(
                target = target,
                createIfMissing = false,
                wakeIfPaused = true,
                retryOnPaused = false,
            ) { envd, workspaceDir ->
                for (rel in deduplicated) {
                    if (job?.isActive == false) throw CancellationException()
                    val info = envd.statOrNull(joinSandboxPath(workspaceDir, rel))
                    if (info != null && info.isSymlink) {
                        throw WorkspaceFileOperationException(
                            WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED,
                            "Symbolic links cannot be deleted here: $rel",
                        )
                    }
                }
                val deleted = mutableListOf<String>()
                val failures = mutableListOf<WorkspaceDeleteItemResult>()
                for (rel in deduplicated) {
                    if (job?.isActive == false) throw CancellationException()
                    try {
                        val remotePath = joinSandboxPath(workspaceDir, rel)
                        val res = envd.exec(
                            args = listOf("/bin/sh", "-c", DELETE_ENTRY_SCRIPT, "sh", workspaceDir, remotePath, "true"),
                            timeoutMillis = DEFAULT_OP_TIMEOUT_MS,
                        )
                        when (res.exitCode) {
                            0, EXIT_NOT_FOUND -> deleted += rel
                            EXIT_ESCAPE -> failures += WorkspaceDeleteItemResult(
                                path = rel,
                                deleted = false,
                                error = "Path escapes workspace root: $rel",
                                errorCode = WorkspaceFileOperationException.INVALID_PATH,
                            )
                            else -> failures += WorkspaceDeleteItemResult(
                                path = rel,
                                deleted = false,
                                error = res.stderr.trim().ifEmpty { "Delete failed: $rel" },
                                errorCode = WorkspaceFileOperationException.FILE_IO_ERROR,
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        failures += WorkspaceDeleteItemResult(
                            path = rel,
                            deleted = false,
                            error = t.message ?: "Delete failed: $rel",
                            errorCode = (t as? WorkspaceFileOperationException)?.code,
                        )
                    }
                }
                WorkspaceDeleteResult(deleted, failures)
            }
        }
    }

    override fun moveFile(root: String, source: String, target: String, overwrite: Boolean): WorkspaceFileEntry =
        withRootLock(root) {
            val srcRel = normalizeRelative(source)
            val dstRel = normalizeRelative(target)
            require(srcRel.isNotEmpty()) { "Refusing to move workspace root" }
            require(dstRel.isNotEmpty()) { "Invalid target path" }
            require(dstRel != srcRel && !dstRel.startsWith("$srcRel/")) { "Cannot move $source into itself" }
            val wsTarget = requireTarget(root)
            if (!sessions.exists(wsTarget.workspaceId)) throw SandboxNotCreatedException()
            withSandbox(
                target = wsTarget,
                createIfMissing = false,
                wakeIfPaused = true,
                retryOnPaused = false,
            ) { envd, workspaceDir ->
                val srcRemote = joinSandboxPath(workspaceDir, srcRel)
                val dstRemote = joinSandboxPath(workspaceDir, dstRel)
                val res = envd.exec(
                    args = listOf(
                        "/bin/sh",
                        "-c",
                        MOVE_ENTRY_SCRIPT,
                        "sh",
                        workspaceDir,
                        srcRemote,
                        dstRemote,
                        overwrite.toString(),
                    ),
                    timeoutMillis = DEFAULT_OP_TIMEOUT_MS,
                )
                parseEntryActionResult(res, dstRel, source, target, isCopy = false)
            }
        }

    override fun copyFile(root: String, source: String, target: String): WorkspaceFileEntry =
        withRootLock(root) {
            val srcRel = normalizeRelative(source)
            val dstRel = normalizeRelative(target)
            require(srcRel.isNotEmpty()) { "Refusing to copy workspace root" }
            require(dstRel.isNotEmpty()) { "Invalid target path" }
            require(dstRel != srcRel && !dstRel.startsWith("$srcRel/")) { "Cannot copy a directory into itself" }
            val wsTarget = requireTarget(root)
            if (!sessions.exists(wsTarget.workspaceId)) throw SandboxNotCreatedException()
            withSandbox(
                target = wsTarget,
                operationMillis = FILE_TRANSFER_TIMEOUT_MS,
                createIfMissing = false,
                wakeIfPaused = true,
                retryOnPaused = false,
            ) { envd, workspaceDir ->
                val srcRemote = joinSandboxPath(workspaceDir, srcRel)
                val dstRemote = joinSandboxPath(workspaceDir, dstRel)
                val res = envd.exec(
                    args = listOf(
                        "/bin/sh",
                        "-c",
                        COPY_ENTRY_SCRIPT,
                        "sh",
                        workspaceDir,
                        srcRemote,
                        dstRemote,
                    ),
                    timeoutMillis = FILE_TRANSFER_TIMEOUT_MS,
                )
                parseEntryActionResult(res, dstRel, source, target, isCopy = true)
            }
        }

    override suspend fun transferFiles(
        sourceRoot: String,
        paths: List<String>,
        targetRoot: String,
        targetDir: String,
        mode: WorkspaceTransferMode,
        onProgress: (WorkspaceTransferProgress) -> Unit,
    ): WorkspaceTransferResult = withContext(Dispatchers.IO) {
        coroutineContext.ensureActive()
        val items = WorkspaceFileTransfer.dedupeSelection(paths).filter { it.isNotEmpty() }
        require(items.isNotEmpty()) { "Nothing selected" }
        val dstDirRel = normalizeRelative(targetDir)
        val results = ArrayList<WorkspaceTransferItemResult>(items.size)
        for ((idx, srcRel) in items.withIndex()) {
            coroutineContext.ensureActive()
            val name = srcRel.substringAfterLast('/')
            onProgress(WorkspaceTransferProgress(idx, items.size, name))
            results += try {
                if (sourceRoot == targetRoot) {
                    val srcParent = srcRel.substringBeforeLast('/', "")
                    if (mode == WorkspaceTransferMode.MOVE && srcParent == dstDirRel) {
                        throw WorkspaceFileOperationException(
                            WorkspaceFileOperationException.TRANSFER_SAME_LOCATION,
                            "Item is already in the destination folder: $srcRel",
                        )
                    }
                    if (dstDirRel == srcRel || dstDirRel.startsWith("$srcRel/")) {
                        throw WorkspaceFileOperationException(
                            WorkspaceFileOperationException.TRANSFER_INTO_ITSELF,
                            "Cannot transfer a directory into itself: $srcRel",
                        )
                    }
                    val target = requireTarget(sourceRoot)
                    if (!sessions.exists(target.workspaceId)) throw SandboxNotCreatedException()
                    withSuspendingRootLock(sourceRoot) {
                        withSandbox(
                            target = target,
                            operationMillis = FILE_TRANSFER_TIMEOUT_MS,
                            createIfMissing = false,
                            wakeIfPaused = true,
                            retryOnPaused = false,
                        ) { envd, workspaceDir ->
                            if (dstDirRel.isNotEmpty()) {
                                val dInfo = envd.statOrNull(joinSandboxPath(workspaceDir, dstDirRel))
                                require(dInfo != null && dInfo.isDirectory) { "Target directory does not exist: $targetDir" }
                            }
                            val srcRemote = joinSandboxPath(workspaceDir, srcRel)
                            val srcInfo = envd.statOrNull(srcRemote)
                                ?: throw WorkspaceFileOperationException(
                                    WorkspaceFileOperationException.FILE_NOT_FOUND,
                                    "Missing source: $srcRel",
                                )
                            if (srcInfo.isSymlink) {
                                throw WorkspaceFileOperationException(
                                    WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED,
                                    "Symbolic links cannot be transferred: $srcRel",
                                )
                            }
                            val dstRel = findAvailableName(envd, workspaceDir, dstDirRel, name, isDirectory = srcInfo.isDirectory)
                            val dstRemote = joinSandboxPath(workspaceDir, dstRel)
                            val script = if (mode == WorkspaceTransferMode.MOVE) MOVE_ENTRY_SCRIPT else COPY_ENTRY_SCRIPT
                            val args = if (mode == WorkspaceTransferMode.MOVE) {
                                listOf("/bin/sh", "-c", script, "sh", workspaceDir, srcRemote, dstRemote, "false")
                            } else {
                                listOf("/bin/sh", "-c", script, "sh", workspaceDir, srcRemote, dstRemote)
                            }
                            val res = envd.exec(args = args, timeoutMillis = FILE_TRANSFER_TIMEOUT_MS)
                            parseEntryActionResult(res, dstRel, srcRel, dstRel, isCopy = mode == WorkspaceTransferMode.COPY)
                            WorkspaceTransferItemResult(
                                source = srcRel,
                                target = dstRel,
                                isDirectory = srcInfo.isDirectory,
                                renamed = dstRel.substringAfterLast('/') != name,
                            )
                        }
                    }
                } else {
                    transferCrossSandbox(sourceRoot, srcRel, targetRoot, dstDirRel, mode)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                WorkspaceTransferItemResult(
                    source = srcRel,
                    errorCode = (t as? WorkspaceFileOperationException)?.code ?: WorkspaceFileOperationException.FILE_IO_ERROR,
                    error = t.message ?: t.javaClass.simpleName,
                )
            }
        }
        WorkspaceTransferResult(results)
    }

    override suspend fun importFromHost(
        sourceRoot: File,
        paths: List<String>,
        root: String,
        area: WorkspaceStorageArea,
        targetDir: String,
        onProgress: (WorkspaceTransferProgress) -> Unit,
    ): WorkspaceTransferResult = withContext(Dispatchers.IO) {
        requireFilesArea(area)
        val job = coroutineContext[Job]
        val target = requireTarget(root)
        withSuspendingRootLock(root) {
            val baseCanonical = sourceRoot.canonicalFile
            val dstDirRel = normalizeRelative(targetDir)
            val results = ArrayList<WorkspaceTransferItemResult>(paths.size)
            withSandbox(
                target = target,
                operationMillis = FILE_TRANSFER_TIMEOUT_MS,
                createIfMissing = true,
                wakeIfPaused = true,
                retryOnPaused = false,
            ) { envd, workspaceDir ->
                ensureSandboxDir(envd, workspaceDir, dstDirRel)
                for ((idx, rel) in paths.withIndex()) {
                    if (job?.isActive == false) throw CancellationException()
                    val clean = normalizeRelative(rel)
                    val srcFile = File(baseCanonical, clean).canonicalFile
                    val name = srcFile.name
                    onProgress(WorkspaceTransferProgress(idx, paths.size, name))
                    results += try {
                        require(srcFile.path.startsWith(baseCanonical.path + File.separator) && srcFile.exists()) {
                            "Source missing: $rel"
                        }
                        if (Files.isSymbolicLink(File(baseCanonical, clean).toPath())) {
                            throw WorkspaceFileOperationException(
                                WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED,
                                "Symbolic links cannot be transferred: $rel",
                            )
                        }
                        val dstRel = findAvailableName(envd, workspaceDir, dstDirRel, name, isDirectory = srcFile.isDirectory)
                        if (srcFile.isDirectory) {
                            ensureSandboxDir(envd, workspaceDir, dstRel)
                            try {
                                uploadLocalTree(envd, srcFile, workspaceDir, dstRel, job)
                            } catch (t: Throwable) {
                                runCatching { envd.remove(joinSandboxPath(workspaceDir, dstRel)) }
                                throw t
                            }
                        } else {
                            uploadLocalFile(envd, srcFile, workspaceDir, dstRel)
                        }
                        WorkspaceTransferItemResult(
                            source = clean,
                            target = dstRel,
                            isDirectory = srcFile.isDirectory,
                            renamed = dstRel.substringAfterLast('/') != name,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        WorkspaceTransferItemResult(
                            source = clean,
                            errorCode = (t as? WorkspaceFileOperationException)?.code ?: WorkspaceFileOperationException.FILE_IO_ERROR,
                            error = t.message ?: t.javaClass.simpleName,
                        )
                    }
                }
            }
            WorkspaceTransferResult(results)
        }
    }

    override suspend fun importFolderFromHost(
        sourceDir: File,
        name: String,
        root: String,
        area: WorkspaceStorageArea,
        targetDir: String,
        onProgress: (WorkspaceTransferProgress) -> Unit,
    ): WorkspaceTransferItemResult = withContext(Dispatchers.IO) {
        requireFilesArea(area)
        val job = coroutineContext[Job]
        val target = requireTarget(root)
        withSuspendingRootLock(root) {
            withSandbox(
                target = target,
                operationMillis = FILE_TRANSFER_TIMEOUT_MS,
                createIfMissing = true,
                wakeIfPaused = true,
                retryOnPaused = false,
            ) { envd, workspaceDir ->
                val dstDirRel = normalizeRelative(targetDir)
                ensureSandboxDir(envd, workspaceDir, dstDirRel)
                val dstRel = findAvailableName(envd, workspaceDir, dstDirRel, name, isDirectory = true)
                onProgress(WorkspaceTransferProgress(0, 1, name))
                ensureSandboxDir(envd, workspaceDir, dstRel)
                try {
                    uploadLocalTree(envd, sourceDir.canonicalFile, workspaceDir, dstRel, job)
                } catch (t: Throwable) {
                    runCatching { envd.remove(joinSandboxPath(workspaceDir, dstRel)) }
                    throw t
                }
                WorkspaceTransferItemResult(
                    source = name,
                    target = dstRel,
                    isDirectory = true,
                    renamed = dstRel.substringAfterLast('/') != name,
                )
            }
        }
    }

    /** 供 [me.rerere.workspace.ssh.RoutingWorkspaceBackend.transferFiles] 跨后端下载到宿主暂存目录；跳过符号链接，不懒创建 */
    fun downloadToHost(root: String, path: String, localTarget: File) {
        val target = requireTarget(root)
        if (!sessions.exists(target.workspaceId)) throw SandboxNotCreatedException()
        val rel = normalizeRelative(path)
        require(rel.isNotEmpty()) { "Refusing to download workspace root" }
        withSandbox(
            target = target,
            operationMillis = FILE_TRANSFER_TIMEOUT_MS,
            createIfMissing = false,
            wakeIfPaused = true,
            retryOnPaused = false,
        ) { envd, workspaceDir ->
            val remoteSource = joinSandboxPath(workspaceDir, rel)
            val info = envd.statOrNull(remoteSource)
                ?: throw WorkspaceFileOperationException(
                    WorkspaceFileOperationException.FILE_NOT_FOUND,
                    "Missing source: $path",
                )
            if (info.isSymlink) {
                throw WorkspaceFileOperationException(
                    WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED,
                    "Symbolic links cannot be transferred",
                )
            }
            downloadTree(envd, remoteSource, localTarget, info)
        }
    }

    override fun glob(root: String, pattern: String, path: String): List<WorkspaceFileEntry> {
        require(pattern.isNotBlank()) { "Glob pattern is required" }
        val target = requireTarget(root)
        if (!sessions.exists(target.workspaceId)) return emptyList()
        val matcher = FileSystems.getDefault().getPathMatcher("glob:$pattern")
        val startRel = normalizeRelative(path)
        return withSandbox(target = target, createIfMissing = false, wakeIfPaused = true) { envd, workspaceDir ->
            val startRemote = joinSandboxPath(workspaceDir, startRel)
            val startInfo = envd.statOrNull(startRemote)
                ?: throw IllegalArgumentException("Path does not exist: $path")
            require(startInfo.isDirectory) { "Path is not a directory: $path" }
            val results = mutableListOf<WorkspaceFileEntry>()
            walkSandbox(envd, workspaceDir, startRel) { entry ->
                if (results.size >= config.maxListEntries) return@walkSandbox false
                if (matcher.matches(FileSystems.getDefault().getPath(entry.path))) {
                    results += entry
                }
                true
            }
            results
        }
    }

    override fun grep(
        root: String,
        query: String,
        path: String,
        regex: Boolean,
        ignoreCase: Boolean,
        includeGlob: String?,
    ): List<WorkspaceSearchMatch> {
        require(query.isNotBlank()) { "Search query is required" }
        val target = requireTarget(root)
        if (!sessions.exists(target.workspaceId)) return emptyList()
        val options = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
        val matcher = if (regex) Regex(query, options) else Regex(Regex.escape(query), options)
        val includeMatcher = includeGlob?.takeIf { it.isNotBlank() }?.let {
            FileSystems.getDefault().getPathMatcher("glob:$it")
        }
        val startRel = normalizeRelative(path)
        return withSandbox(
            target = target,
            operationMillis = FILE_TRANSFER_TIMEOUT_MS,
            createIfMissing = false,
            wakeIfPaused = true,
            retryOnPaused = true,
        ) { envd, workspaceDir ->
            val startRemote = joinSandboxPath(workspaceDir, startRel)
            val startInfo = envd.statOrNull(startRemote)
                ?: throw IllegalArgumentException("Path does not exist: $path")
            val results = mutableListOf<WorkspaceSearchMatch>()
            fun searchFile(relPath: String) {
                if (includeMatcher != null && !includeMatcher.matches(FileSystems.getDefault().getPath(relPath))) return
                try {
                    envd.openDownload(joinSandboxPath(workspaceDir, relPath)) { input ->
                        results.collectTextMatches(relPath, input, matcher, config.maxSearchResults)
                    }
                } catch (_: IOException) {
                    return
                }
            }
            if (!startInfo.isDirectory) {
                if (!startInfo.isSymlink) searchFile(startRel)
            } else {
                walkSandbox(envd, workspaceDir, startRel) { entry ->
                    if (results.size >= config.maxSearchResults) return@walkSandbox false
                    if (!entry.isDirectory && !entry.symbolicLink) searchFile(entry.path)
                    results.size < config.maxSearchResults
                }
            }
            results
        }
    }

    // ---- 命令执行（触发懒创建，独立进程组，仅公网开启时注入 SANDBOX_HOST） -------------------------

    override fun executeCommand(
        root: String,
        command: String,
        cwd: String,
        timeoutMillis: Long,
        stdin: ByteArray?,
        mounts: WorkspaceMountSelection,
        shellCompatibilityMode: Boolean,
    ): WorkspaceCommandResult {
        require(command.isNotBlank()) { "Command is required" }
        require(timeoutMillis > 0L) { "Command timeout must be positive" }
        val target = requireTarget(root)
        val workspaceDir = workspaceDirOf(target)
        val effectiveRel = resolveCommandCwdRelative(workspaceDir, cwd, mounts.filesScope)
        val workingDir = joinSandboxPath(workspaceDir, effectiveRel)
        val allowedScopeDir = mounts.filesScope?.let { joinSandboxPath(workspaceDir, it) }.orEmpty()
        val createRootIfMissing = (mounts.filesScope == null && effectiveRel.isEmpty()).toString()
        return withSandbox(
            target = target,
            operationMillis = timeoutMillis,
            createIfMissing = true,
            wakeIfPaused = true,
            retryOnPaused = true,
        ) { envd, _ ->
            envd.exec(
                args = listOf(
                    "/bin/sh",
                    "-c",
                    EXEC_CWD_WRAPPER,
                    "sh",
                    workingDir,
                    allowedScopeDir,
                    createRootIfMissing,
                    command,
                ),
                timeoutMillis = timeoutMillis,
                stdin = stdin,
            )
        }
    }

    // ---- 内部辅助逻辑 ----------------------------------------------------------------------------

    private sealed interface LocalMountRoute {
        data class PhoneLocalReadOnly(val cleanGuest: String) : LocalMountRoute
        data class ProceedSandbox(val cleanGuest: String) : LocalMountRoute
        data class Rejected(val message: String) : LocalMountRoute
    }

    private data class ResolvedSandboxPath(
        val remotePath: String,
        val allowedRoot: String,
        val scoped: Boolean,
    )

    private fun requireFilesArea(area: WorkspaceStorageArea) {
        if (area == WorkspaceStorageArea.LINUX) {
            throw UnsupportedOperationException("Cloud sandbox workspace has no local Linux area")
        }
    }

    private fun remoteLocalMountSelection(mounts: WorkspaceMountSelection): WorkspaceMountSelection {
        val allowed = if (mounts.filesScope != null) REMOTE_SCOPED_LOCAL_MOUNTS else REMOTE_UNSCOPED_LOCAL_MOUNTS
        return WorkspaceMountSelection(
            exposedTargets = mounts.exposedTargets intersect allowed,
            filesScope = mounts.filesScope,
        )
    }

    private fun classifyLocalMount(guestPath: String, mounts: WorkspaceMountSelection): LocalMountRoute {
        val cleanGuest = normalizeExternalGuestPath(guestPath)
        if (cleanGuest == "/device" || cleanGuest.startsWith("/device/")) {
            return LocalMountRoute.Rejected("Device directories are not available on cloud sandbox workspaces: $guestPath")
        }
        val hitsOptionalMount = WorkspaceManager.OPTIONAL_AGENT_MOUNT_TARGETS.any { target ->
            cleanGuest == target || cleanGuest.startsWith("$target/")
        }
        if (hitsOptionalMount) {
            val allowed = if (mounts.filesScope != null) REMOTE_SCOPED_LOCAL_MOUNTS else REMOTE_UNSCOPED_LOCAL_MOUNTS
            return if (localBackend.hasBoundAgentMount(cleanGuest, mounts, allowed)) {
                LocalMountRoute.PhoneLocalReadOnly(cleanGuest)
            } else {
                LocalMountRoute.Rejected("Path is not available in this cloud sandbox workspace: $guestPath")
            }
        }
        return LocalMountRoute.ProceedSandbox(cleanGuest)
    }

    private fun resolveSandboxRootfsPath(
        workspaceDir: String,
        cleanGuest: String,
        originalPath: String,
        mounts: WorkspaceMountSelection,
    ): ResolvedSandboxPath {
        val wsVirtual = WorkspaceManager.ROOTFS_WORKSPACE_DIR
        val mapped = when {
            cleanGuest == wsVirtual -> workspaceDir
            cleanGuest.startsWith("$wsVirtual/") -> joinSandboxPath(workspaceDir, cleanGuest.removePrefix("$wsVirtual/"))
            else -> cleanGuest
        }
        val scope = mounts.filesScope
        if (scope != null) {
            val scopeDir = joinSandboxPath(workspaceDir, scope)
            if (mapped != scopeDir && !mapped.startsWith("$scopeDir/")) {
                throw IllegalArgumentException(WorkspaceFilesScope.outsideMessage(scope))
            }
            return ResolvedSandboxPath(remotePath = mapped, allowedRoot = scopeDir, scoped = true)
        }
        if (!mounts.allowSystemRootfs) {
            if (workspaceDir != "/" && mapped != workspaceDir && !mapped.startsWith("$workspaceDir/")) {
                throw IllegalArgumentException("Path is outside the sandbox workspace directory: $originalPath")
            }
            return ResolvedSandboxPath(remotePath = mapped, allowedRoot = workspaceDir, scoped = false)
        }
        return ResolvedSandboxPath(remotePath = mapped, allowedRoot = "/", scoped = false)
    }

    private fun resolveCommandCwdRelative(
        workspaceDir: String,
        rawCwd: String,
        filesScope: String?,
    ): String {
        require('\u0000' !in rawCwd) { "Invalid working directory" }
        val unified = rawCwd.replace('\\', '/').trim()
        if (unified.isEmpty() || unified == ".") {
            return filesScope.orEmpty()
        }
        require(unified.split('/').none { it == ".." }) { "Working directory escapes workspace root: $rawCwd" }
        val rel = if (unified.startsWith("/")) {
            val clean = normalizeExternalGuestPath(unified)
            val wsVirtual = WorkspaceManager.ROOTFS_WORKSPACE_DIR
            when {
                clean == wsVirtual -> ""
                clean.startsWith("$wsVirtual/") -> normalizeRelative(clean.removePrefix("$wsVirtual/"))
                clean == workspaceDir -> ""
                workspaceDir != "/" && clean.startsWith("$workspaceDir/") ->
                    normalizeRelative(clean.removePrefix("$workspaceDir/"))
                workspaceDir == "/" -> normalizeRelative(clean)
                else -> throw IllegalArgumentException(
                    if (filesScope != null) WorkspaceFilesScope.outsideMessage(filesScope)
                    else "Working directory is outside the sandbox workspace directory: $rawCwd",
                )
            }
        } else {
            normalizeRelative(unified)
        }
        if (filesScope != null) {
            require(WorkspaceFilesScope.contains(filesScope, rel)) {
                WorkspaceFilesScope.outsideMessage(filesScope)
            }
        }
        return rel
    }

    private fun existingReadPath(envd: E2bEnvd, workspaceDir: String, path: String): String {
        val exact = normalizeRelative(path)
        if (path == path.trim() || envd.statOrNull(joinSandboxPath(workspaceDir, exact)) != null) return exact
        return normalizeRelative(path.trim())
    }

    private fun readBoundedSandboxFileBytes(envd: E2bEnvd, remotePath: String, maxBytes: Long): ByteArray {
        val info = envd.statOrNull(remotePath)
            ?: throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.FILE_NOT_FOUND,
                "File does not exist",
            )
        if (info.isDirectory) {
            throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.FILE_NOT_FILE,
                "Path is not a file",
            )
        }
        if (info.size > maxBytes) {
            throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.CONTENT_TOO_LARGE,
                "Text content is too large",
            )
        }
        return try {
            envd.downloadBounded(remotePath, maxBytes) { it.readBytes() }
        } catch (_: WorkspaceFileReadLimitExceededException) {
            throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.CONTENT_TOO_LARGE,
                "Text content is too large",
            )
        } catch (_: EnvdNotFoundException) {
            throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.FILE_NOT_FOUND,
                "File does not exist",
            )
        }
    }

    private fun listRawChildren(envd: E2bEnvd, remoteDir: String): List<EnvdEntry> {
        val cleanDir = remoteDir.trimEnd('/').ifEmpty { "/" }
        return envd.list(remoteDir, depth = 1)
            .filter { entry ->
                val name = entry.name.ifEmpty { entry.path.substringAfterLast('/') }
                val cleanEntry = entry.path.trimEnd('/').ifEmpty { "/" }
                val directChild = !entry.path.startsWith("/") ||
                    cleanEntry.substringBeforeLast('/', "").ifEmpty { "/" } == cleanDir
                name.isNotEmpty() &&
                    name != "." &&
                    name != ".." &&
                    cleanEntry != cleanDir &&
                    directChild &&
                    !name.startsWith(".l2s.") &&
                    !name.startsWith(WORKSPACE_TEMP_FILE_PREFIX)
            }
            .map { entry ->
                if (entry.name.isNotEmpty()) entry else entry.copy(name = entry.path.substringAfterLast('/'))
            }
    }

    private fun listSandboxDir(
        envd: E2bEnvd,
        remoteDir: String,
        relPrefix: String,
        skipSymlinks: Boolean = false,
    ): List<WorkspaceFileEntry> =
        listRawChildren(envd, remoteDir)
            .asSequence()
            .filter { !skipSymlinks || !it.isSymlink }
            .map { entry ->
                val childRel = if (relPrefix.isEmpty()) entry.name else "$relPrefix/${entry.name}"
                WorkspaceFileEntry(
                    path = childRel,
                    name = entry.name,
                    isDirectory = entry.isDirectory,
                    sizeBytes = if (entry.isDirectory) 0L else entry.size,
                    updatedAt = entry.modifiedAt,
                    symbolicLink = entry.isSymlink,
                )
            }
            .sortedWith(compareBy<WorkspaceFileEntry> { !it.isDirectory }.thenBy { it.name.lowercase() }.thenBy { it.name })
            .toList()

    private fun walkSandbox(
        envd: E2bEnvd,
        workspaceDir: String,
        relDir: String,
        onEntry: (WorkspaceFileEntry) -> Boolean,
    ): Boolean {
        val entries = listSandboxDir(envd, joinSandboxPath(workspaceDir, relDir), relDir, skipSymlinks = true)
        for (entry in entries) {
            if (entry.name == ".git" || entry.name == "node_modules") continue
            if (!onEntry(entry)) return false
            if (entry.isDirectory && !walkSandbox(envd, workspaceDir, entry.path, onEntry)) return false
        }
        return true
    }

    private fun ensureWorkspaceRootDir(envd: E2bEnvd, workspaceDir: String) {
        if (workspaceDir == "/") return
        val existing = envd.statOrNull(workspaceDir)
        if (existing == null) {
            envd.makeDir(workspaceDir)
        } else if (!existing.isDirectory) {
            throw IOException("Workspace root exists and is not a directory: $workspaceDir")
        }
    }

    private fun ensureSandboxDir(envd: E2bEnvd, workspaceDir: String, relDir: String) {
        if (relDir.isEmpty()) {
            ensureWorkspaceRootDir(envd, workspaceDir)
            return
        }
        val remoteDir = joinSandboxPath(workspaceDir, relDir)
        val res = envd.exec(
            args = listOf("/bin/sh", "-c", MKDIR_P_SCRIPT, "sh", workspaceDir, remoteDir),
            timeoutMillis = DEFAULT_OP_TIMEOUT_MS,
        )
        handleMkdirResult(res, relDir, strictCreate = false)
    }

    private fun verifyStrictCreateParent(envd: E2bEnvd, workspaceDir: String, parentRemote: String, targetRemote: String) {
        val res = envd.exec(
            args = listOf("/bin/sh", "-c", CHECK_STRICT_CREATE_PARENT_SCRIPT, "sh", workspaceDir, parentRemote, targetRemote),
            timeoutMillis = DEFAULT_OP_TIMEOUT_MS,
        )
        when (res.exitCode) {
            0 -> Unit
            EXIT_PARENT_MISSING -> throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.PARENT_NOT_FOUND,
                "Parent directory does not exist",
            )
            EXIT_PARENT_NOT_DIR -> throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.PARENT_NOT_DIRECTORY,
                "Parent is not a directory",
            )
            EXIT_SYMLINK -> throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED,
                "Parent contains symbolic link",
            )
            EXIT_EXISTS -> throw WorkspaceFileAlreadyExistsException()
            EXIT_ESCAPE -> throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.INVALID_PATH,
                "Path escapes workspace root",
            )
            else -> throw SandboxException(
                "Failed to verify parent directory (exit ${res.exitCode})" +
                    res.stderr.trim().takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty(),
            )
        }
    }

    private fun verifyScopedRootExists(envd: E2bEnvd, scopeDir: String) {
        val res = envd.exec(
            args = listOf("/bin/sh", "-c", VERIFY_SCOPED_PATH_SCRIPT, "sh", scopeDir, scopeDir, "false"),
            timeoutMillis = DEFAULT_OP_TIMEOUT_MS,
        )
        if (res.exitCode != 0) {
            throw IllegalArgumentException(WorkspaceFilesScope.UNAVAILABLE_MESSAGE)
        }
    }

    private fun verifyScopedPath(envd: E2bEnvd, scopeDir: String, remotePath: String, isStat: Boolean) {
        val res = envd.exec(
            args = listOf("/bin/sh", "-c", VERIFY_SCOPED_PATH_SCRIPT, "sh", scopeDir, remotePath, isStat.toString()),
            timeoutMillis = DEFAULT_OP_TIMEOUT_MS,
        )
        when (res.exitCode) {
            0 -> Unit
            EXIT_SCOPE_MISSING -> throw IllegalArgumentException(WorkspaceFilesScope.UNAVAILABLE_MESSAGE)
            EXIT_SYMLINK -> throw IllegalArgumentException("Symbolic link is not allowed inside scoped directory")
            EXIT_PARENT_NOT_DIR -> throw IllegalArgumentException("Parent path is not a directory")
            EXIT_ESCAPE -> throw IllegalArgumentException(WorkspaceFilesScope.OUTSIDE_MESSAGE)
            else -> throw SandboxException(
                "Failed to verify scoped path (exit ${res.exitCode})" +
                    res.stderr.trim().takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty(),
            )
        }
    }

    private fun atomicWriteMapped(
        envd: E2bEnvd,
        bytes: ByteArray,
        options: EnvdAtomicWriteOptions,
    ): EnvdAtomicWriteResult = mapWriteErrors {
        envd.writeFileAtomically(bytes, options)
    }

    private fun atomicWriteStreamMapped(
        envd: E2bEnvd,
        content: RequestBody,
        options: EnvdAtomicWriteOptions,
    ): EnvdAtomicWriteResult = mapWriteErrors {
        envd.writeFileAtomically(content, options)
    }

    private inline fun <T> mapWriteErrors(block: () -> T): T = try {
        block()
    } catch (e: SandboxFileExistsException) {
        throw WorkspaceFileAlreadyExistsException(e)
    } catch (_: SandboxRevisionConflictException) {
        throw WorkspaceFileRevisionConflictException()
    } catch (e: SandboxSymlinkException) {
        throw WorkspaceFileOperationException(
            WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED,
            e.message ?: "Symbolic link is not allowed",
            e,
        )
    } catch (e: SandboxPathEscapeException) {
        throw WorkspaceFileOperationException(
            WorkspaceFileOperationException.INVALID_PATH,
            e.message ?: "Path escapes allowed root",
            e,
        )
    } catch (e: EnvdNotFoundException) {
        throw WorkspaceFileOperationException(
            WorkspaceFileOperationException.PARENT_NOT_FOUND,
            e.message ?: "Parent directory does not exist",
            e,
        )
    }

    private fun handleMkdirResult(res: WorkspaceCommandResult, displayPath: String, strictCreate: Boolean): Long {
        if (res.timedOut) throw SandboxException("Timed out creating directory: $displayPath")
        return when (res.exitCode) {
            0 -> (res.stdout.trim().toLongOrNull() ?: 0L) * 1000L
            EXIT_EXISTS -> throw WorkspaceFileAlreadyExistsException()
            EXIT_PARENT_MISSING -> throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.PARENT_NOT_FOUND,
                "Parent directory does not exist",
            )
            EXIT_PARENT_NOT_DIR -> throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.PARENT_NOT_DIRECTORY,
                "Parent is not a directory",
            )
            EXIT_SYMLINK -> throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED,
                if (strictCreate) "Parent contains symbolic link" else "Symbolic link is not allowed: $displayPath",
            )
            EXIT_ESCAPE -> throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.INVALID_PATH,
                "Path escapes workspace root: $displayPath",
            )
            else -> throw SandboxException(
                "Failed to create directory $displayPath (exit ${res.exitCode})" +
                    res.stderr.trim().takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty(),
            )
        }
    }

    private fun parseEntryActionResult(
        res: WorkspaceCommandResult,
        dstRel: String,
        source: String,
        target: String,
        isCopy: Boolean,
    ): WorkspaceFileEntry {
        val action = if (isCopy) "copy" else "move"
        if (res.timedOut) throw SandboxException("Timed out trying to $action $source to $target")
        return when (res.exitCode) {
            0 -> {
                val parts = res.stdout.trim().split(WHITESPACE_REGEX)
                val isDir = parts.getOrNull(0) == "d"
                val size = if (isDir) 0L else (parts.getOrNull(1)?.toLongOrNull() ?: 0L)
                val mtime = (parts.getOrNull(2)?.toLongOrNull() ?: 0L) * 1000L
                WorkspaceFileEntry(
                    path = dstRel,
                    name = dstRel.substringAfterLast('/'),
                    isDirectory = isDir,
                    sizeBytes = size,
                    updatedAt = mtime,
                )
            }
            EXIT_NOT_FOUND -> throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.FILE_NOT_FOUND,
                "Source does not exist: $source",
            )
            EXIT_EXISTS -> if (isCopy) {
                throw WorkspaceFileAlreadyExistsException()
            } else {
                throw IllegalArgumentException("Target already exists: $target")
            }
            EXIT_PARENT_MISSING -> throw IllegalArgumentException("Target parent does not exist: $target")
            EXIT_ESCAPE -> throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.INVALID_PATH,
                "Path escapes workspace root",
            )
            EXIT_SYMLINK -> throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED,
                "Symbolic link is not allowed: $source",
            )
            else -> throw SandboxException(
                "Failed to $action $source to $target (exit ${res.exitCode})" +
                    res.stderr.trim().takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty(),
            )
        }
    }

    private fun findAvailableName(
        envd: E2bEnvd,
        workspaceDir: String,
        dirRel: String,
        name: String,
        isDirectory: Boolean,
    ): String {
        val dirRemote = joinSandboxPath(workspaceDir, dirRel)
        val existingNames = runCatching { listRawChildren(envd, dirRemote).mapTo(HashSet()) { it.name } }.getOrDefault(emptySet())
        if (name !in existingNames) {
            val baseRel = if (dirRel.isEmpty()) name else "$dirRel/$name"
            if (envd.statOrNull(joinSandboxPath(workspaceDir, baseRel)) == null) return baseRel
        }
        var n = 1
        while (n <= MAX_NAME_ATTEMPTS) {
            val candidateName = WorkspaceNames.fitConflictName(name, n++, isDirectory = isDirectory)
            if (candidateName in existingNames) continue
            val candidateRel = if (dirRel.isEmpty()) candidateName else "$dirRel/$candidateName"
            if (envd.statOrNull(joinSandboxPath(workspaceDir, candidateRel)) == null) return candidateRel
        }
        throw WorkspaceFileAlreadyExistsException()
    }

    private fun uploadLocalFile(envd: E2bEnvd, localFile: File, workspaceDir: String, remoteRel: String) {
        localFile.inputStream().use { input ->
            atomicWriteStreamMapped(
                envd = envd,
                content = inputStreamRequestBody(input, contentLength = localFile.length()),
                options = EnvdAtomicWriteOptions(
                    targetPath = joinSandboxPath(workspaceDir, remoteRel),
                    allowedRoot = workspaceDir,
                    overwrite = false,
                    createMissingParents = false,
                    timeoutMillis = FILE_TRANSFER_TIMEOUT_MS,
                ),
            )
        }
    }

    private fun uploadLocalTree(
        envd: E2bEnvd,
        localDir: File,
        workspaceDir: String,
        remoteRel: String,
        job: Job?,
    ) {
        val children = localDir.listFiles().orEmpty().sortedBy { it.name }
        for (child in children) {
            if (job?.isActive == false) throw CancellationException()
            if (Files.isSymbolicLink(child.toPath())) continue
            val childRel = if (remoteRel.isEmpty()) child.name else "$remoteRel/${child.name}"
            if (child.isDirectory) {
                ensureSandboxDir(envd, workspaceDir, childRel)
                uploadLocalTree(envd, child, workspaceDir, childRel, job)
            } else if (child.isFile) {
                uploadLocalFile(envd, child, workspaceDir, childRel)
            }
        }
    }

    private fun downloadTree(envd: E2bEnvd, remotePath: String, localTarget: File, info: EnvdEntry) {
        if (info.isDirectory) {
            localTarget.mkdirs()
            for (child in listRawChildren(envd, remotePath)) {
                if (child.isSymlink) continue
                val childRemote = "${remotePath.trimEnd('/')}/${child.name}"
                downloadTree(envd, childRemote, File(localTarget, child.name), child)
            }
        } else {
            localTarget.parentFile?.mkdirs()
            localTarget.outputStream().use { out -> envd.download(remotePath, out) }
        }
    }

    private suspend fun transferCrossSandbox(
        sourceRoot: String,
        srcRel: String,
        targetRoot: String,
        dstDirRel: String,
        mode: WorkspaceTransferMode,
    ): WorkspaceTransferItemResult {
        val name = srcRel.substringAfterLast('/')
        val stageDir = Files.createTempDirectory(localTempRoot.apply { mkdirs() }.toPath(), "sandbox-xfer-").toFile()
        try {
            val localItem = File(stageDir, name)
            downloadToHost(sourceRoot, srcRel, localItem)
            val imported = importFromHost(
                sourceRoot = stageDir,
                paths = listOf(name),
                root = targetRoot,
                area = WorkspaceStorageArea.FILES,
                targetDir = dstDirRel,
            ).items.single()
            if (imported.target == null) return imported.copy(source = srcRel)
            // 仅在目标确认完整写入成功后才删除源端
            if (mode == WorkspaceTransferMode.MOVE) {
                deleteFile(sourceRoot, srcRel, recursive = imported.isDirectory, area = WorkspaceStorageArea.FILES)
            }
            return imported.copy(source = srcRel)
        } finally {
            stageDir.deleteRecursively()
        }
    }

    private fun inputStreamRequestBody(input: InputStream, contentLength: Long = -1L): RequestBody =
        object : RequestBody() {
            override fun contentType() = OCTET_STREAM_MEDIA_TYPE
            override fun contentLength(): Long = contentLength
            override fun isOneShot(): Boolean = true
            override fun writeTo(sink: BufferedSink) {
                val buffer = ByteArray(UPLOAD_CHUNK_BYTES)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > 0) sink.write(buffer, 0, read)
                }
            }
        }

    private fun normalizeRelative(path: String): String {
        require('\u0000' !in path) { "Path contains invalid character" }
        val cleaned = path.replace('\\', '/').trim('/')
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

    private fun normalizeExternalGuestPath(raw: String): String {
        require('\u0000' !in raw) { "Invalid path" }
        val unified = raw.replace('\\', '/').trimStart()
        require(unified.isNotEmpty() && unified.startsWith('/')) { "Invalid path: $raw" }
        require(unified.split('/').none { it == ".." }) { "Path escapes workspace root: parent traversal is not allowed" }
        val segments = unified.split('/').filter { it.isNotEmpty() && it != "." }
        return "/" + segments.joinToString("/")
    }

    private fun joinSandboxPath(baseDir: String, relative: String): String {
        if (relative.isEmpty()) return baseDir
        return if (baseDir == "/") "/$relative" else "${baseDir.trimEnd('/')}/$relative"
    }

    private fun commonParent(a: String, b: String): String {
        val partsA = if (a.isEmpty()) emptyList() else a.split('/')
        val partsB = if (b.isEmpty()) emptyList() else b.split('/')
        val len = minOf(partsA.size, partsB.size)
        var common = 0
        while (common < len && partsA[common] == partsB[common]) common++
        return partsA.take(common).joinToString("/")
    }

    private companion object {
        const val DEFAULT_OP_TIMEOUT_MS = 30_000L
        const val FILE_TRANSFER_TIMEOUT_MS = 180_000L
        const val UPLOAD_CHUNK_BYTES = 16 * 1024
        const val MAX_NAME_ATTEMPTS = 10_000
        val OCTET_STREAM_MEDIA_TYPE = "application/octet-stream".toMediaType()
        val WHITESPACE_REGEX = Regex("\\s+")

        val REMOTE_SCOPED_LOCAL_MOUNTS = setOf("/tool_outputs")
        val REMOTE_UNSCOPED_LOCAL_MOUNTS = setOf("/tool_outputs", "/subagent_runs")

        const val EXIT_EXISTS = 73
        const val EXIT_PARENT_MISSING = 74
        const val EXIT_ESCAPE = 75
        const val EXIT_SYMLINK = 76
        const val EXIT_IS_DIR = 77
        const val EXIT_PARENT_NOT_DIR = 78
        const val EXIT_NOT_FOUND = 79
        const val EXIT_SCOPE_MISSING = 80

        val EXEC_CWD_WRAPPER = """
            set -eu
            WORKDIR="${'$'}1"
            SCOPE="${'$'}2"
            CREATE_ROOT="${'$'}3"
            CMD="${'$'}4"

            is_within_root() {
              p="${'$'}1"
              r="${'$'}2"
              if [ "${'$'}r" = "/" ]; then return 0; fi
              if [ "${'$'}p" = "${'$'}r" ]; then return 0; fi
              case "${'$'}p" in
                "${'$'}r"/*) return 0 ;;
                *) return 1 ;;
              esac
            }

            if [ -n "${'$'}SCOPE" ]; then
              if [ ! -d "${'$'}SCOPE" ] || [ -L "${'$'}SCOPE" ]; then
                printf '%s\n' "The selected working directory no longer exists" >&2
                exit 1
              fi
              REAL_SCOPE=${'$'}(cd -P -- "${'$'}SCOPE" && pwd -P)
              cur="${'$'}WORKDIR"
              while [ "${'$'}cur" != "${'$'}SCOPE" ] && [ "${'$'}cur" != "/" ]; do
                if [ -L "${'$'}cur" ]; then
                  printf '%s\n' "Symbolic link is not allowed in scoped working directory" >&2
                  exit 1
                fi
                cur=${'$'}(dirname -- "${'$'}cur")
              done
              if [ ! -d "${'$'}WORKDIR" ]; then
                printf '%s\n' "Working directory does not exist" >&2
                exit 1
              fi
              REAL_WORK=${'$'}(cd -P -- "${'$'}WORKDIR" && pwd -P)
              if ! is_within_root "${'$'}REAL_WORK" "${'$'}REAL_SCOPE"; then
                printf '%s\n' "Path is outside the selected working directory" >&2
                exit 1
              fi
              cd -P -- "${'$'}REAL_WORK"
            else
              if [ "${'$'}CREATE_ROOT" = "true" ] && [ ! -e "${'$'}WORKDIR" ]; then
                mkdir -p -- "${'$'}WORKDIR"
              fi
              cd -- "${'$'}WORKDIR"
            fi

            if [ -x /bin/bash ]; then
              exec /bin/bash -c "${'$'}CMD"
            else
              exec /bin/sh -c "${'$'}CMD"
            fi
        """.trimIndent()

        val MKDIR_P_SCRIPT = """
            set -eu
            ROOT="${'$'}1"
            TARGET="${'$'}2"
            is_within_root() {
              p="${'$'}1"; r="${'$'}2"
              if [ "${'$'}r" = "/" ] || [ "${'$'}p" = "${'$'}r" ]; then return 0; fi
              case "${'$'}p" in "${'$'}r"/*) return 0 ;; *) return 1 ;; esac
            }
            if [ ! -e "${'$'}ROOT" ]; then mkdir -p -- "${'$'}ROOT"; fi
            if [ ! -d "${'$'}ROOT" ]; then exit $EXIT_ESCAPE; fi
            REAL_ROOT=${'$'}(cd -P -- "${'$'}ROOT" && pwd -P)
            ANC="${'$'}TARGET"
            while [ "${'$'}ANC" != "/" ] && [ ! -e "${'$'}ANC" ] && [ ! -L "${'$'}ANC" ]; do
              ANC=${'$'}(dirname -- "${'$'}ANC")
            done
            if [ ! -d "${'$'}ANC" ]; then exit $EXIT_PARENT_NOT_DIR; fi
            REAL_ANC=${'$'}(cd -P -- "${'$'}ANC" && pwd -P)
            if ! is_within_root "${'$'}REAL_ANC" "${'$'}REAL_ROOT"; then exit $EXIT_ESCAPE; fi
            mkdir -p -- "${'$'}TARGET"
            REAL_TARGET=${'$'}(cd -P -- "${'$'}TARGET" && pwd -P)
            if ! is_within_root "${'$'}REAL_TARGET" "${'$'}REAL_ROOT"; then exit $EXIT_ESCAPE; fi
            stat -c '%Y' -- "${'$'}REAL_TARGET" 2>/dev/null || printf '0\n'
        """.trimIndent()

        val STRICT_MKDIR_SCRIPT = """
            set -eu
            ROOT="${'$'}1"
            TARGET="${'$'}2"
            ENSURE_ROOT="${'$'}3"
            is_within_root() {
              p="${'$'}1"; r="${'$'}2"
              if [ "${'$'}r" = "/" ] || [ "${'$'}p" = "${'$'}r" ]; then return 0; fi
              case "${'$'}p" in "${'$'}r"/*) return 0 ;; *) return 1 ;; esac
            }
            if [ "${'$'}ENSURE_ROOT" = "true" ] && [ ! -e "${'$'}ROOT" ]; then mkdir -p -- "${'$'}ROOT"; fi
            if [ ! -e "${'$'}ROOT" ] && [ ! -L "${'$'}ROOT" ]; then exit $EXIT_PARENT_MISSING; fi
            if [ -L "${'$'}ROOT" ]; then exit $EXIT_SYMLINK; fi
            if [ ! -d "${'$'}ROOT" ]; then exit $EXIT_PARENT_NOT_DIR; fi
            REAL_ROOT=${'$'}(cd -P -- "${'$'}ROOT" && pwd -P)
            PARENT=${'$'}(dirname -- "${'$'}TARGET")
            BASE=${'$'}(basename -- "${'$'}TARGET")
            cur="${'$'}PARENT"
            while [ "${'$'}cur" != "${'$'}ROOT" ] && [ "${'$'}cur" != "/" ]; do
              if [ -L "${'$'}cur" ]; then exit $EXIT_SYMLINK; fi
              cur=${'$'}(dirname -- "${'$'}cur")
            done
            if [ ! -e "${'$'}PARENT" ] && [ ! -L "${'$'}PARENT" ]; then exit $EXIT_PARENT_MISSING; fi
            if [ -L "${'$'}PARENT" ]; then exit $EXIT_SYMLINK; fi
            if [ ! -d "${'$'}PARENT" ]; then exit $EXIT_PARENT_NOT_DIR; fi
            REAL_PARENT=${'$'}(cd -P -- "${'$'}PARENT" && pwd -P)
            if ! is_within_root "${'$'}REAL_PARENT" "${'$'}REAL_ROOT"; then exit $EXIT_ESCAPE; fi
            REAL_TARGET="${'$'}REAL_PARENT/${'$'}BASE"
            if [ -e "${'$'}REAL_TARGET" ] || [ -L "${'$'}REAL_TARGET" ]; then exit $EXIT_EXISTS; fi
            mkdir -- "${'$'}REAL_TARGET"
            stat -c '%Y' -- "${'$'}REAL_TARGET" 2>/dev/null || printf '0\n'
        """.trimIndent()

        val CHECK_STRICT_CREATE_PARENT_SCRIPT = """
            set -eu
            ROOT="${'$'}1"
            PARENT="${'$'}2"
            TARGET="${'$'}3"
            is_within_root() {
              p="${'$'}1"; r="${'$'}2"
              if [ "${'$'}r" = "/" ] || [ "${'$'}p" = "${'$'}r" ]; then return 0; fi
              case "${'$'}p" in "${'$'}r"/*) return 0 ;; *) return 1 ;; esac
            }
            if [ ! -e "${'$'}ROOT" ] && [ ! -L "${'$'}ROOT" ]; then exit $EXIT_PARENT_MISSING; fi
            if [ -L "${'$'}ROOT" ]; then exit $EXIT_SYMLINK; fi
            if [ ! -d "${'$'}ROOT" ]; then exit $EXIT_PARENT_NOT_DIR; fi
            REAL_ROOT=${'$'}(cd -P -- "${'$'}ROOT" && pwd -P)
            cur="${'$'}PARENT"
            while [ "${'$'}cur" != "${'$'}ROOT" ] && [ "${'$'}cur" != "/" ]; do
              if [ -L "${'$'}cur" ]; then exit $EXIT_SYMLINK; fi
              cur=${'$'}(dirname -- "${'$'}cur")
            done
            if [ ! -e "${'$'}PARENT" ] && [ ! -L "${'$'}PARENT" ]; then exit $EXIT_PARENT_MISSING; fi
            if [ -L "${'$'}PARENT" ]; then exit $EXIT_SYMLINK; fi
            if [ ! -d "${'$'}PARENT" ]; then exit $EXIT_PARENT_NOT_DIR; fi
            REAL_PARENT=${'$'}(cd -P -- "${'$'}PARENT" && pwd -P)
            if ! is_within_root "${'$'}REAL_PARENT" "${'$'}REAL_ROOT"; then exit $EXIT_ESCAPE; fi
            if [ -e "${'$'}TARGET" ] || [ -L "${'$'}TARGET" ]; then exit $EXIT_EXISTS; fi
        """.trimIndent()

        val VERIFY_SCOPED_PATH_SCRIPT = """
            set -eu
            SCOPE="${'$'}1"
            TARGET="${'$'}2"
            IS_STAT="${'$'}3"
            is_within_root() {
              p="${'$'}1"; r="${'$'}2"
              if [ "${'$'}r" = "/" ] || [ "${'$'}p" = "${'$'}r" ]; then return 0; fi
              case "${'$'}p" in "${'$'}r"/*) return 0 ;; *) return 1 ;; esac
            }
            if [ ! -d "${'$'}SCOPE" ] || [ -L "${'$'}SCOPE" ]; then exit $EXIT_SCOPE_MISSING; fi
            REAL_SCOPE=${'$'}(cd -P -- "${'$'}SCOPE" && pwd -P)
            cur="${'$'}TARGET"
            while [ "${'$'}cur" != "${'$'}SCOPE" ] && [ "${'$'}cur" != "/" ]; do
              if [ -L "${'$'}cur" ]; then exit $EXIT_SYMLINK; fi
              if [ "${'$'}cur" != "${'$'}TARGET" ] && [ -e "${'$'}cur" ] && [ ! -d "${'$'}cur" ]; then
                if [ "${'$'}IS_STAT" != "true" ]; then exit $EXIT_PARENT_NOT_DIR; fi
              fi
              cur=${'$'}(dirname -- "${'$'}cur")
            done
            if [ "${'$'}cur" != "${'$'}SCOPE" ]; then exit $EXIT_ESCAPE; fi
            ANC="${'$'}TARGET"
            while [ "${'$'}ANC" != "${'$'}SCOPE" ] && [ ! -e "${'$'}ANC" ] && [ ! -L "${'$'}ANC" ]; do
              ANC=${'$'}(dirname -- "${'$'}ANC")
            done
            if [ -L "${'$'}ANC" ]; then exit $EXIT_SYMLINK; fi
            if [ -d "${'$'}ANC" ]; then
              REAL_ANC=${'$'}(cd -P -- "${'$'}ANC" && pwd -P)
              if ! is_within_root "${'$'}REAL_ANC" "${'$'}REAL_SCOPE"; then exit $EXIT_ESCAPE; fi
            elif [ -e "${'$'}ANC" ]; then
              REAL_P=${'$'}(cd -P -- "${'$'}(dirname -- "${'$'}ANC")" && pwd -P)
              if ! is_within_root "${'$'}REAL_P" "${'$'}REAL_SCOPE"; then exit $EXIT_ESCAPE; fi
            fi
        """.trimIndent()

        val DELETE_ENTRY_SCRIPT = """
            set -eu
            ROOT="${'$'}1"
            TARGET="${'$'}2"
            RECURSIVE="${'$'}3"
            is_within_root() {
              p="${'$'}1"; r="${'$'}2"
              if [ "${'$'}r" = "/" ] || [ "${'$'}p" = "${'$'}r" ]; then return 0; fi
              case "${'$'}p" in "${'$'}r"/*) return 0 ;; *) return 1 ;; esac
            }
            if [ ! -d "${'$'}ROOT" ]; then exit $EXIT_NOT_FOUND; fi
            REAL_ROOT=${'$'}(cd -P -- "${'$'}ROOT" && pwd -P)
            PARENT=${'$'}(dirname -- "${'$'}TARGET")
            BASE=${'$'}(basename -- "${'$'}TARGET")
            if [ ! -d "${'$'}PARENT" ]; then exit $EXIT_NOT_FOUND; fi
            REAL_PARENT=${'$'}(cd -P -- "${'$'}PARENT" && pwd -P)
            if ! is_within_root "${'$'}REAL_PARENT" "${'$'}REAL_ROOT"; then exit $EXIT_ESCAPE; fi
            REAL_TARGET="${'$'}REAL_PARENT/${'$'}BASE"
            if [ ! -e "${'$'}REAL_TARGET" ] && [ ! -L "${'$'}REAL_TARGET" ]; then exit $EXIT_NOT_FOUND; fi
            if [ -L "${'$'}REAL_TARGET" ]; then
              rm -f -- "${'$'}REAL_TARGET"
            elif [ -d "${'$'}REAL_TARGET" ]; then
              if [ "${'$'}RECURSIVE" != "true" ]; then exit $EXIT_IS_DIR; fi
              rm -rf -- "${'$'}REAL_TARGET"
            else
              rm -f -- "${'$'}REAL_TARGET"
            fi
        """.trimIndent()

        val DELETE_FILE_ONLY_SCRIPT = """
            set -eu
            ROOT="${'$'}1"
            TARGET="${'$'}2"
            SCOPED="${'$'}3"
            is_within_root() {
              p="${'$'}1"; r="${'$'}2"
              if [ "${'$'}r" = "/" ] || [ "${'$'}p" = "${'$'}r" ]; then return 0; fi
              case "${'$'}p" in "${'$'}r"/*) return 0 ;; *) return 1 ;; esac
            }
            if [ ! -d "${'$'}ROOT" ]; then exit $EXIT_NOT_FOUND; fi
            if [ "${'$'}SCOPED" = "true" ] && [ -L "${'$'}ROOT" ]; then exit $EXIT_SYMLINK; fi
            REAL_ROOT=${'$'}(cd -P -- "${'$'}ROOT" && pwd -P)
            PARENT=${'$'}(dirname -- "${'$'}TARGET")
            BASE=${'$'}(basename -- "${'$'}TARGET")
            if [ "${'$'}SCOPED" = "true" ]; then
              cur="${'$'}PARENT"
              while [ "${'$'}cur" != "${'$'}ROOT" ] && [ "${'$'}cur" != "/" ]; do
                if [ -L "${'$'}cur" ]; then exit $EXIT_SYMLINK; fi
                cur=${'$'}(dirname -- "${'$'}cur")
              done
            fi
            if [ ! -d "${'$'}PARENT" ]; then exit $EXIT_NOT_FOUND; fi
            REAL_PARENT=${'$'}(cd -P -- "${'$'}PARENT" && pwd -P)
            if ! is_within_root "${'$'}REAL_PARENT" "${'$'}REAL_ROOT"; then exit $EXIT_ESCAPE; fi
            REAL_TARGET="${'$'}REAL_PARENT/${'$'}BASE"
            if [ ! -e "${'$'}REAL_TARGET" ] && [ ! -L "${'$'}REAL_TARGET" ]; then exit $EXIT_NOT_FOUND; fi
            if [ -L "${'$'}REAL_TARGET" ] && [ "${'$'}SCOPED" = "true" ]; then exit $EXIT_SYMLINK; fi
            if [ -d "${'$'}REAL_TARGET" ] && [ ! -L "${'$'}REAL_TARGET" ]; then exit $EXIT_IS_DIR; fi
            rm -f -- "${'$'}REAL_TARGET"
        """.trimIndent()

        val MOVE_ENTRY_SCRIPT = """
            set -eu
            ROOT="${'$'}1"
            SRC="${'$'}2"
            DST="${'$'}3"
            OVERWRITE="${'$'}4"
            is_within_root() {
              p="${'$'}1"; r="${'$'}2"
              if [ "${'$'}r" = "/" ] || [ "${'$'}p" = "${'$'}r" ]; then return 0; fi
              case "${'$'}p" in "${'$'}r"/*) return 0 ;; *) return 1 ;; esac
            }
            if [ ! -d "${'$'}ROOT" ]; then exit $EXIT_NOT_FOUND; fi
            REAL_ROOT=${'$'}(cd -P -- "${'$'}ROOT" && pwd -P)
            SRC_P=${'$'}(dirname -- "${'$'}SRC"); SRC_B=${'$'}(basename -- "${'$'}SRC")
            if [ ! -d "${'$'}SRC_P" ]; then exit $EXIT_NOT_FOUND; fi
            REAL_SRC_P=${'$'}(cd -P -- "${'$'}SRC_P" && pwd -P)
            if ! is_within_root "${'$'}REAL_SRC_P" "${'$'}REAL_ROOT"; then exit $EXIT_ESCAPE; fi
            REAL_SRC="${'$'}REAL_SRC_P/${'$'}SRC_B"
            if [ ! -e "${'$'}REAL_SRC" ] && [ ! -L "${'$'}REAL_SRC" ]; then exit $EXIT_NOT_FOUND; fi
            DST_P=${'$'}(dirname -- "${'$'}DST"); DST_B=${'$'}(basename -- "${'$'}DST")
            if [ ! -e "${'$'}DST_P" ]; then
              ANC="${'$'}DST_P"
              while [ "${'$'}ANC" != "/" ] && [ ! -e "${'$'}ANC" ] && [ ! -L "${'$'}ANC" ]; do
                ANC=${'$'}(dirname -- "${'$'}ANC")
              done
              if [ ! -d "${'$'}ANC" ]; then exit $EXIT_PARENT_MISSING; fi
              REAL_ANC=${'$'}(cd -P -- "${'$'}ANC" && pwd -P)
              if ! is_within_root "${'$'}REAL_ANC" "${'$'}REAL_ROOT"; then exit $EXIT_ESCAPE; fi
              mkdir -p -- "${'$'}DST_P"
            fi
            if [ ! -d "${'$'}DST_P" ]; then exit $EXIT_PARENT_MISSING; fi
            REAL_DST_P=${'$'}(cd -P -- "${'$'}DST_P" && pwd -P)
            if ! is_within_root "${'$'}REAL_DST_P" "${'$'}REAL_ROOT"; then exit $EXIT_ESCAPE; fi
            REAL_DST="${'$'}REAL_DST_P/${'$'}DST_B"
            if [ -e "${'$'}REAL_DST" ] || [ -L "${'$'}REAL_DST" ]; then
              if [ "${'$'}OVERWRITE" != "true" ]; then exit $EXIT_EXISTS; fi
              BACKUP="${'$'}REAL_DST_P/${WORKSPACE_TEMP_FILE_PREFIX}mv-${'$'}${'$'}"
              mv -- "${'$'}REAL_DST" "${'$'}BACKUP"
              if ! mv -- "${'$'}REAL_SRC" "${'$'}REAL_DST"; then
                mv -- "${'$'}BACKUP" "${'$'}REAL_DST" 2>/dev/null || true
                exit 1
              fi
              rm -rf -- "${'$'}BACKUP" 2>/dev/null || true
            else
              mv -- "${'$'}REAL_SRC" "${'$'}REAL_DST"
            fi
            if [ -d "${'$'}REAL_DST" ] && [ ! -L "${'$'}REAL_DST" ]; then
              TYPE="d"; SIZE=0
            else
              TYPE="f"; SIZE=${'$'}(wc -c < "${'$'}REAL_DST" 2>/dev/null || printf '0')
            fi
            MTIME=${'$'}(stat -c '%Y' -- "${'$'}REAL_DST" 2>/dev/null || printf '0')
            printf '%s %s %s\n' "${'$'}TYPE" "${'$'}SIZE" "${'$'}MTIME"
        """.trimIndent()

        val COPY_ENTRY_SCRIPT = """
            set -eu
            ROOT="${'$'}1"
            SRC="${'$'}2"
            DST="${'$'}3"
            is_within_root() {
              p="${'$'}1"; r="${'$'}2"
              if [ "${'$'}r" = "/" ] || [ "${'$'}p" = "${'$'}r" ]; then return 0; fi
              case "${'$'}p" in "${'$'}r"/*) return 0 ;; *) return 1 ;; esac
            }
            if [ ! -d "${'$'}ROOT" ]; then exit $EXIT_NOT_FOUND; fi
            REAL_ROOT=${'$'}(cd -P -- "${'$'}ROOT" && pwd -P)
            SRC_P=${'$'}(dirname -- "${'$'}SRC"); SRC_B=${'$'}(basename -- "${'$'}SRC")
            if [ ! -d "${'$'}SRC_P" ]; then exit $EXIT_NOT_FOUND; fi
            REAL_SRC_P=${'$'}(cd -P -- "${'$'}SRC_P" && pwd -P)
            if ! is_within_root "${'$'}REAL_SRC_P" "${'$'}REAL_ROOT"; then exit $EXIT_ESCAPE; fi
            REAL_SRC="${'$'}REAL_SRC_P/${'$'}SRC_B"
            if [ ! -e "${'$'}REAL_SRC" ] && [ ! -L "${'$'}REAL_SRC" ]; then exit $EXIT_NOT_FOUND; fi
            if [ -L "${'$'}REAL_SRC" ]; then exit $EXIT_SYMLINK; fi
            DST_P=${'$'}(dirname -- "${'$'}DST"); DST_B=${'$'}(basename -- "${'$'}DST")
            if [ ! -d "${'$'}DST_P" ]; then exit $EXIT_PARENT_MISSING; fi
            REAL_DST_P=${'$'}(cd -P -- "${'$'}DST_P" && pwd -P)
            if ! is_within_root "${'$'}REAL_DST_P" "${'$'}REAL_ROOT"; then exit $EXIT_ESCAPE; fi
            REAL_DST="${'$'}REAL_DST_P/${'$'}DST_B"
            if [ -e "${'$'}REAL_DST" ] || [ -L "${'$'}REAL_DST" ]; then exit $EXIT_EXISTS; fi
            cp -R -P -- "${'$'}REAL_SRC" "${'$'}REAL_DST"
            if [ -d "${'$'}REAL_DST" ]; then
              TYPE="d"; SIZE=0
            else
              TYPE="f"; SIZE=${'$'}(wc -c < "${'$'}REAL_DST" 2>/dev/null || printf '0')
            fi
            MTIME=${'$'}(stat -c '%Y' -- "${'$'}REAL_DST" 2>/dev/null || printf '0')
            printf '%s %s %s\n' "${'$'}TYPE" "${'$'}SIZE" "${'$'}MTIME"
        """.trimIndent()
    }
}
