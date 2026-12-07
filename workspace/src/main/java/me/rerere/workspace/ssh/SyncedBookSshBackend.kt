package me.rerere.workspace.ssh

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
import me.rerere.workspace.WorkspaceFilesScope
import me.rerere.workspace.WorkspaceImportNode
import me.rerere.workspace.WorkspaceImportResult
import me.rerere.workspace.WorkspaceMountSelection
import me.rerere.workspace.WorkspacePathInfo
import me.rerere.workspace.WorkspacePty
import me.rerere.workspace.WorkspaceSearchMatch
import me.rerere.workspace.WorkspaceShellRequest
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.WorkspaceSubprocess
import me.rerere.workspace.WorkspaceSubprocessRequest
import me.rerere.workspace.WorkspaceSourceText
import me.rerere.workspace.WorkspaceTextSnapshot
import me.rerere.workspace.WorkspaceTextWriteResult
import me.rerere.workspace.WorkspaceTransferMode
import me.rerere.workspace.WorkspaceTransferItemResult
import me.rerere.workspace.WorkspaceTransferProgress
import me.rerere.workspace.WorkspaceTransferResult
import me.rerere.workspace.workspaceRevision
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Write-through cached SSH/SFTP backend for Book-mode remote workspaces (`remoteEnabled && bookMode`).
 *
 * - Keeps a mirror of the remote PC folder in the FILES area of the sibling local root `<root>.remote`, so `BookStore`,
 *   `BookHistoryStore`, `BookLocks`, `TurnReview`, and `BookBranches` work natively without modification, with their
 *   history beside the mirror; the workspace's own `files/` (a phone book from before binding) is never touched.
 * - Never auto-creates `.book/book.json` on the PC: `withWriteThrough(requireManifest = true)` throws
 *   [RemoteBookUninitializedException] when `.book/book.json` is absent on the PC.
 * - Fails fast before local writes if the PC is unreachable (no offline split-brain).
 */
class SyncedBookSshBackend(
    private val pool: SshConnectionPool,
    private val sshBackend: SshWorkspaceBackend,
    private val localBackend: LocalWorkspaceBackend,
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : WorkspaceBackend {
    private val syncMutexes = ConcurrentHashMap<String, Mutex>()
    private val rootGenerations = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()
    private val stableStatCache = ConcurrentHashMap<String, StableFileObservation>()
    private val localHashCache = ConcurrentHashMap<String, CachedLocalHash>()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Volatile
    var onRemotePulled: ((root: String) -> Unit)? = null

    /** Called with each mirror file a pull is about to delete or overwrite, before it does (version history keeps it). */
    @Volatile
    var beforePullReplaces: ((File) -> Unit)? = null

    @Serializable
    private data class SyncedEntry(
        val isDirectory: Boolean,
        val remoteSize: Long = 0L,
        val remoteMtimeSec: Int = 0,
        val localSha256: String? = null,
        val skippedLarge: Boolean = false,
    )

    @Serializable
    private data class RemoteSyncState(
        val remoteBase: String,
        val anchorMtimeSec: Int = 0,
        val entries: Map<String, SyncedEntry> = emptyMap(),
        val endpointKey: String = "",
    )

    private data class LocalTreeSnapshot(
        val dirs: Set<String>,
        val files: Map<String, LocalFileFingerprint>,
    )

    private data class LocalFileFingerprint(
        val size: Long,
        val mtimeMs: Long,
        val sha256: String,
    )

    private data class LocalFileIdentity(
        val fileKey: Any,
        val size: Long,
        val mtimeMs: Long,
        val ctimeMs: Long,
    )

    private data class CachedLocalHash(
        val identity: LocalFileIdentity,
        val sha256: String,
        val observedWallMs: Long,
    )

    private data class PullOutcome(
        val changed: Boolean,
        val endpointKey: String?,
        val remotePath: String?,
    )

    private data class StableFileObservation(
        val endpointKey: String,
        val remoteBase: String,
        val remoteSize: Long,
        val remoteMtimeSec: Int,
        val sha256: String,
        val firstObservedMonoMs: Long,
        val verifiedStable: Boolean,
    ) {
        fun matches(endpointKey: String, remoteBase: String, size: Long, mtimeSec: Int, sha256: String): Boolean =
            this.endpointKey == endpointKey &&
                this.remoteBase == remoteBase &&
                this.remoteSize == size &&
                this.remoteMtimeSec == mtimeSec &&
                this.sha256 == sha256
    }

    private fun rootGeneration(root: String): Long =
        rootGenerations.computeIfAbsent(root) { java.util.concurrent.atomic.AtomicLong(0L) }.get()

    private fun invalidateRootUnlocked(root: String) {
        rootGenerations.computeIfAbsent(root) { java.util.concurrent.atomic.AtomicLong(0L) }.incrementAndGet()
        clearStableCache(root)
        clearLocalHashCache(root)
    }

    private fun stableKey(root: String, rel: String): String = "$root\u0000$rel"

    private fun clearStableCache(root: String) {
        val prefix = "$root\u0000"
        stableStatCache.keys.removeIf { it.startsWith(prefix) }
    }

    private fun clearLocalHashCache(root: String) {
        val prefix = "$root\u0000"
        localHashCache.keys.removeIf { it.startsWith(prefix) }
    }

    private fun recordObservedFile(
        root: String,
        rel: String,
        endpointKey: String,
        remoteBase: String,
        size: Long,
        mtimeSec: Int,
        sha256: String,
    ) {
        val key = stableKey(root, rel)
        val now = monotonicMs()
        stableStatCache.compute(key) { _, existing ->
            if (existing != null && existing.matches(endpointKey, remoteBase, size, mtimeSec, sha256)) {
                val stable = existing.verifiedStable || (now - existing.firstObservedMonoMs >= RACY_STABLE_MS)
                existing.copy(verifiedStable = stable)
            } else {
                StableFileObservation(
                    endpointKey = endpointKey,
                    remoteBase = remoteBase,
                    remoteSize = size,
                    remoteMtimeSec = mtimeSec,
                    sha256 = sha256,
                    firstObservedMonoMs = now,
                    verifiedStable = false,
                )
            }
        }
    }

    private fun <T> withSyncLock(root: String, block: () -> T): T {
        val mutex = syncMutexes.computeIfAbsent(root) { Mutex() }
        return runBlocking { mutex.lock(); try { block() } finally { mutex.unlock() } }
    }

    private suspend fun <T> withSuspendingSyncLock(root: String, block: suspend () -> T): T =
        syncMutexes.computeIfAbsent(root) { Mutex() }.withLock { block() }

    /**
     * Runs [block] on the local `files/` directory with pre-pull & post-push synchronization.
     * When [requireManifest] is true and the PC lacks `.book/book.json`, throws
     * [RemoteBookUninitializedException] without touching the PC.
     */
    suspend fun <T> withWriteThrough(
        root: String,
        requireManifest: Boolean = false,
        block: suspend (File) -> T,
    ): T = withContext(Dispatchers.IO) {
        var pulledChanged = false
        try {
            withSuspendingSyncLock(root) {
                localBackend.ensureWorkspace(mirror(root))
                val pull = syncPullUnlocked(root, requireManifest = requireManifest, failIfOffline = true)
                pulledChanged = pull.changed
                val filesDir = localBackend.filesDir(mirror(root))
                val before = snapshotLocalTree(root, filesDir)
                val result = block(filesDir)
                val after = snapshotLocalTree(root, filesDir)
                try {
                    pushLocalDiffUnlocked(
                        root = root,
                        filesDir = filesDir,
                        before = before,
                        after = after,
                        expectedEndpointKey = pull.endpointKey,
                        expectedRemotePath = pull.remotePath,
                    )
                } catch (e: WorkspaceFileOperationException) {
                    if (e.code == WorkspaceFileOperationException.CONTENT_TOO_LARGE) {
                        // Restore local mirror from PC when push was rejected before any remote mutation.
                        val reconciled = runCatching {
                            syncPullUnlocked(root, requireManifest = false, failIfOffline = false)
                        }.getOrNull()
                        if (reconciled == null || reconciled.endpointKey == null) {
                            invalidateMirrorOfflineEligibilityUnlocked(root)
                        }
                    }
                    throw e
                }
                result
            }
        } finally {
            if (pulledChanged) {
                runCatching { onRemotePulled?.invoke(root) }
            }
        }
    }

    /** Pulls the PC's changes into the mirror (fails when the PC is unreachable); true when something changed. */
    suspend fun pull(
        root: String,
        preWalkValidate: ((SshTarget) -> Unit)? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        withSuspendingSyncLock(root) {
            localBackend.ensureWorkspace(mirror(root))
            syncPullUnlocked(root, requireManifest = false, failIfOffline = true, preWalkValidate = preWalkValidate).changed
        }
    }

    /**
     * Explicitly initializes book mode on the remote PC directory: pulls existing files,
     * invokes [initializer] to create `.book/book.json` + `.book/{chapters,branches}`,
     * and pushes the created structure to the PC.
     */
    suspend fun initializeBook(
        root: String,
        initializer: suspend (File) -> Unit,
    ) = withContext(Dispatchers.IO) {
        var pulledChanged = false
        try {
            withSuspendingSyncLock(root) {
                localBackend.ensureWorkspace(mirror(root))
                val pull = syncPullUnlocked(root, requireManifest = false, failIfOffline = true)
                pulledChanged = pull.changed
                val filesDir = localBackend.filesDir(mirror(root))
                val before = snapshotLocalTree(root, filesDir)
                initializer(filesDir)
                val after = snapshotLocalTree(root, filesDir)
                pushLocalDiffUnlocked(
                    root = root,
                    filesDir = filesDir,
                    before = before,
                    after = after,
                    expectedEndpointKey = pull.endpointKey,
                    expectedRemotePath = pull.remotePath,
                )
            }
        } finally {
            if (pulledChanged) {
                runCatching { onRemotePulled?.invoke(root) }
            }
        }
    }

    override fun ensureWorkspace(root: String) {
        localBackend.ensureWorkspace(mirror(root))
    }

    /** The mirror of the PC folder: a sibling root, so the phone's own `files/` (and its book history) are never touched. */
    override fun filesDir(root: String): File = localBackend.filesDir(mirror(root))

    override fun hasRootfs(root: String): Boolean = true

    override fun rootfsEnvironment(root: String): RootfsEnvironment =
        RootfsEnvironment(shell = "ssh", distro = "Remote SSH (Book)")

    override fun workspaceExists(root: String): Boolean = true

    override fun deleteWorkspace(root: String): Boolean {
        pool.evict(root)
        deleteMirror(root)
        return localBackend.deleteWorkspace(root)
    }

    /** Drops the phone-side mirror of the PC folder (and the remote book's history kept beside it). */
    fun deleteMirror(root: String) {
        withSyncLock(root) {
            invalidateRootUnlocked(root)
            localBackend.deleteWorkspace(mirror(root))
        }
    }

    /** Clears only the remote sync baseline file while preserving the mirror and its book history. */
    fun clearSyncState(root: String) {
        withSyncLock(root) {
            invalidateRootUnlocked(root)
            val file = stateFile(root)
            runCatching { file.delete() }
            runCatching { File(file.parentFile, "$STATE_FILE_NAME.tmp").delete() }
        }
    }

    override fun cleanupAllTempDirs() = localBackend.cleanupAllTempDirs()

    override fun listFiles(root: String, path: String, area: WorkspaceStorageArea): List<WorkspaceFileEntry> {
        if (area == WorkspaceStorageArea.LINUX) throw UnsupportedOperationException("Remote workspace has no local Linux area")
        return readAfterBestEffortPull(root) {
            localBackend.listFiles(mirror(root), path, area)
        }
    }

    override fun stat(root: String, path: String, area: WorkspaceStorageArea): WorkspacePathInfo {
        if (area == WorkspaceStorageArea.LINUX) return localBackend.stat(root, path, area)
        return readAfterBestEffortPull(root) {
            localBackend.stat(mirror(root), path, area)
        }
    }

    override fun readText(root: String, path: String): String = readAfterBestEffortPull(root) {
        localBackend.readText(mirror(root), path)
    }

    override fun readTextSnapshot(root: String, path: String, area: WorkspaceStorageArea): WorkspaceTextSnapshot {
        if (area == WorkspaceStorageArea.LINUX) throw UnsupportedOperationException("Remote workspace has no local Linux area")
        return readAfterBestEffortPull(root) {
            localBackend.readTextSnapshot(mirror(root), path, area)
        }
    }

    /**
     * Single-file lightweight editor poll for remote books (ZERO directory `ls` scans):
     * - Unchanged: single `lstat` RPC + 0 bytes downloaded once past the 1s mtime racy window.
     * - Changed/deleted on PC: converges only this single mirror file (with `beforeReplace`, incremental
     *   state update, and outside-lock `onRemotePulled`) so history, locks, and trash stay in sync.
     */
    override fun checkFileChanged(
        root: String,
        path: String,
        expectedRevision: String,
        area: WorkspaceStorageArea,
    ): WorkspaceTextSnapshot? {
        if (area == WorkspaceStorageArea.LINUX) throw UnsupportedOperationException("Remote workspace has no local Linux area")
        val rel = SshRemotePaths.normalizeRelative(path)
        if (rel.isEmpty() || isSyncExcludedPath(rel)) return null
        var mirrorChanged = false
        return try {
            withSyncLock(root) {
                localBackend.ensureWorkspace(mirror(root))
                val filesDir = localBackend.filesDir(mirror(root))
                val localFile = File(filesDir, rel)
                val localPath = localFile.toPath()
                val tempRoot = filesDir.parentFile?.let { File(it, "tmp") }?.apply { mkdirs() }

                pool.withSftp(root) { sftp, target ->
                    val endpointKey = endpointKeyOf(target.config)
                    val remoteBase = target.config.remotePath
                    val sftpTarget = sshBackend.sftpPath(target, rel)
                    val loaded = loadState(root)
                    val matchingState = loaded.takeIf { it.remoteBase == remoteBase && it.endpointKey == endpointKey }
                    val rawAttrs = sshBackend.lstatOrNull(sftp, sftpTarget)

                    if (rawAttrs == null || rawAttrs.isLink || !rawAttrs.isReg) {
                        stableStatCache.remove(stableKey(root, rel))
                        if (Files.isRegularFile(localPath, LinkOption.NOFOLLOW_LINKS)) {
                            if (removeLocalEntryNoFollow(localFile, checkpointFiles = true)) {
                                mirrorChanged = true
                            }
                            if (matchingState != null && rel in matchingState.entries) {
                                saveState(root, matchingState.copy(entries = matchingState.entries - rel))
                            }
                        }
                        return@withSftp null
                    }

                    if (rawAttrs.size > MAX_SYNC_FILE_BYTES) {
                        if (Files.isRegularFile(localPath, LinkOption.NOFOLLOW_LINKS)) {
                            if (removeLocalEntryNoFollow(localFile, checkpointFiles = true)) {
                                mirrorChanged = true
                            }
                        }
                        return@withSftp null
                    }

                    val prev = matchingState?.entries?.get(rel)
                    val obs = stableStatCache[stableKey(root, rel)]
                    val stableHit = obs != null &&
                        obs.matches(endpointKey, remoteBase, rawAttrs.size, rawAttrs.mTime, expectedRevision) &&
                        obs.verifiedStable
                    val isRacy = !stableHit &&
                        matchingState != null &&
                        matchingState.anchorMtimeSec > 0 &&
                        rawAttrs.mTime >= matchingState.anchorMtimeSec - 2

                    val localIsReg = Files.isRegularFile(localPath, LinkOption.NOFOLLOW_LINKS)
                    if (!isRacy && localIsReg && prev != null && !prev.isDirectory && !prev.skippedLarge &&
                        prev.remoteSize == rawAttrs.size && prev.remoteMtimeSec == rawAttrs.mTime &&
                        prev.localSha256 == expectedRevision
                    ) {
                        return@withSftp null
                    }

                    val (downloadedTmp, remoteSha) = downloadRemoteToTempFile(sftp, sftpTarget, rawAttrs.size, tempRoot ?: filesDir.parentFile)
                    try {
                        recordObservedFile(root, rel, endpointKey, remoteBase, rawAttrs.size, rawAttrs.mTime, remoteSha)

                        val localSha = if (localIsReg) runCatching { hashLocalFile(root, rel, localFile) }.getOrNull() else null
                        if (Files.isSymbolicLink(localPath)) {
                            Files.delete(localPath)
                            moveTempFileIntoMirror(downloadedTmp, localFile)
                            mirrorChanged = true
                        } else if (Files.isDirectory(localPath, LinkOption.NOFOLLOW_LINKS)) {
                            removeLocalSubtreeNoFollow(localFile, checkpointFiles = true)
                            moveTempFileIntoMirror(downloadedTmp, localFile)
                            mirrorChanged = true
                        } else if (remoteSha != localSha) {
                            if (localIsReg) beforeReplace(localFile)
                            moveTempFileIntoMirror(downloadedTmp, localFile)
                            mirrorChanged = true
                        } else {
                            downloadedTmp.delete()
                        }

                        if (matchingState != null) {
                            val updatedEntry = SyncedEntry(
                                isDirectory = false,
                                remoteSize = rawAttrs.size,
                                remoteMtimeSec = rawAttrs.mTime,
                                localSha256 = remoteSha,
                            )
                            if (prev != updatedEntry) {
                                val nextAnchor = maxOf(matchingState.anchorMtimeSec, rawAttrs.mTime)
                                saveState(
                                    root,
                                    matchingState.copy(
                                        anchorMtimeSec = nextAnchor,
                                        entries = matchingState.entries + (rel to updatedEntry),
                                    ),
                                )
                            }
                        }

                        if (remoteSha == expectedRevision) return@withSftp null
                        try {
                            val textBytes = if (localFile.isFile) localFile.readBytes() else downloadedTmp.readBytes()
                            WorkspaceTextSnapshot(WorkspaceSourceText(textBytes).content, remoteSha)
                        } catch (e: WorkspaceFileOperationException) {
                            when (e.code) {
                                WorkspaceFileOperationException.FILE_NOT_UTF8,
                                WorkspaceFileOperationException.FILE_NOT_TEXT,
                                WorkspaceFileOperationException.CONTENT_TOO_LARGE,
                                -> null
                                else -> throw e
                            }
                        }
                    } finally {
                        if (downloadedTmp.exists()) downloadedTmp.delete()
                    }
                }
            }
        } finally {
            if (mirrorChanged) {
                runCatching { onRemotePulled?.invoke(root) }
            }
        }
    }

    private fun isSyncExcludedPath(rel: String): Boolean = rel.split('/').any { seg ->
        seg == ".git" || seg == "node_modules" || seg.startsWith(".l2s.") || seg.startsWith(".rikkihub-tmp-")
    }

    override fun writeTextWithRevision(
        root: String,
        path: String,
        text: String,
        expectedRevision: String,
    ): WorkspaceTextWriteResult {
        ensureTextWithinSyncLimit(text, path)
        return writeThroughBlocking(root) {
            localBackend.writeTextWithRevision(mirror(root), path, text, expectedRevision)
        }
    }

    override fun mkdir(root: String, path: String, area: WorkspaceStorageArea): WorkspaceFileEntry {
        if (area == WorkspaceStorageArea.LINUX) throw UnsupportedOperationException("Remote workspace has no local Linux area")
        return writeThroughBlocking(root) { localBackend.mkdir(mirror(root), path, area) }
    }

    override fun createFile(root: String, path: String, text: String): WorkspaceFileEntry {
        ensureTextWithinSyncLimit(text, path)
        return writeThroughBlocking(root) { localBackend.createFile(mirror(root), path, text) }
    }

    override fun createDirectory(root: String, path: String): WorkspaceFileEntry =
        writeThroughBlocking(root) { localBackend.createDirectory(mirror(root), path) }

    override fun writeText(root: String, path: String, text: String, overwrite: Boolean): WorkspaceFileEntry {
        ensureTextWithinSyncLimit(text, path)
        return writeThroughBlocking(root) { localBackend.writeText(mirror(root), path, text, overwrite) }
    }

    override fun importFile(
        root: String,
        destinationPath: String,
        area: WorkspaceStorageArea,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry {
        if (area == WorkspaceStorageArea.LINUX) throw UnsupportedOperationException("Remote workspace has no local Linux area")
        val bounded = BoundedSyncInputStream(inputStream, MAX_SYNC_FILE_BYTES, fileName)
        return writeThroughBlocking(root) { localBackend.importFile(mirror(root), destinationPath, area, fileName, bounded) }
    }

    override suspend fun importFolder(
        root: String,
        destinationPath: String,
        area: WorkspaceStorageArea,
        treeRoot: WorkspaceImportNode,
    ): WorkspaceImportResult {
        if (area == WorkspaceStorageArea.LINUX) throw UnsupportedOperationException("Remote workspace has no local Linux area")
        return withWriteThrough(root, requireManifest = false) {
            localBackend.importFolder(mirror(root), destinationPath, area, treeRoot)
        }
    }

    override suspend fun exportArchive(
        root: String,
        paths: List<String>,
        area: WorkspaceStorageArea,
        outputStream: OutputStream,
    ): WorkspaceArchiveResult {
        if (area == WorkspaceStorageArea.LINUX) throw UnsupportedOperationException("Remote workspace has no local Linux area")
        val changed = withContext(Dispatchers.IO) {
            withSuspendingSyncLock(root) { pullBestEffortUnlocked(root).changed }
        }
        if (changed) {
            runCatching { onRemotePulled?.invoke(root) }
        }
        return localBackend.exportArchive(mirror(root), paths, area, outputStream)
    }

    override suspend fun extractArchive(
        root: String,
        path: String,
        area: WorkspaceStorageArea,
        password: CharArray?,
        nameEncoding: String?,
        onProgress: (WorkspaceExtractProgress) -> Unit,
    ): WorkspaceExtractResult {
        if (area == WorkspaceStorageArea.LINUX) throw UnsupportedOperationException("Remote workspace has no local Linux area")
        return withWriteThrough(root, requireManifest = false) {
            localBackend.extractArchive(mirror(root), path, area, password, nameEncoding, onProgress)
        }
    }

    override fun fileSize(root: String, path: String, area: WorkspaceStorageArea): Long = readAfterBestEffortPull(root) {
        localBackend.fileSize(mirror(root), path, area)
    }

    override fun exportFile(root: String, path: String, area: WorkspaceStorageArea, outputStream: OutputStream) {
        pullBestEffortNotifying(root)
        localBackend.exportFile(mirror(root), path, area, outputStream)
    }

    private data class BookWritePushGuard(
        val filesScope: String? = null,
        val protectBookStructure: Boolean = false,
    )

    private data class PullBestEffortOutcome(
        val changed: Boolean,
        val activeRemoteBase: String,
    )

    private class MirrorSingleFileBackup(
        val targetFile: File,
        val backupFile: File?,
        val createdParents: List<File>,
    ) {
        fun restore() {
            if (backupFile != null) {
                targetFile.parentFile?.mkdirs()
                Files.move(backupFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.deleteIfExists(targetFile.toPath())
                for (dir in createdParents.asReversed()) {
                    runCatching { Files.deleteIfExists(dir.toPath()) }
                }
            }
        }

        fun cleanup() {
            backupFile?.let { runCatching { Files.deleteIfExists(it.toPath()) } }
        }
    }

    private fun captureSingleFileBackup(root: String, filesDir: File, rel: String): MirrorSingleFileBackup {
        val targetFile = File(filesDir, rel)
        val targetPath = targetFile.toPath()
        val tempRoot = localBackend.filesDir(mirror(root)).parentFile?.let { File(it, "tmp") }?.apply { mkdirs() }
        val backupFile = if (Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)) {
            val tmp = File.createTempFile(".rollback-", ".tmp", tempRoot ?: filesDir.parentFile)
            Files.copy(targetPath, tmp.toPath(), StandardCopyOption.REPLACE_EXISTING)
            tmp
        } else {
            null
        }
        val missingParents = mutableListOf<File>()
        var cur = targetFile.parentFile
        val canonicalRoot = filesDir.absoluteFile.normalize()
        while (cur != null && cur.absoluteFile.normalize() != canonicalRoot) {
            if (!Files.exists(cur.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                missingParents += cur
            }
            cur = cur.parentFile
        }
        missingParents.reverse() // shallowest -> deepest; restore deletes deepest-first
        return MirrorSingleFileBackup(targetFile, backupFile, missingParents)
    }

    private fun invalidateMirrorOfflineEligibilityUnlocked(root: String) {
        runCatching { stateFile(root).delete() }
        clearStableCache(root)
        clearLocalHashCache(root)
    }

    private fun remoteLocalMountSelection(mounts: WorkspaceMountSelection): WorkspaceMountSelection {
        val allowed = if (mounts.filesScope != null) setOf("/tool_outputs") else setOf("/tool_outputs", "/subagent_runs")
        return WorkspaceMountSelection(
            exposedTargets = mounts.exposedTargets intersect allowed,
            filesScope = mounts.filesScope,
        )
    }

    private fun requireValidRemoteGuest(
        remoteBase: String,
        cleanGuest: String,
        originalPath: String,
        filesScope: String?,
        protectBookStructure: Boolean = false,
    ): String {
        val rel = SshRemotePaths.resolveRemoteRelativeFromNormalizedGuest(remoteBase, cleanGuest, filesScope)
            ?: throw IllegalArgumentException(
                if (filesScope != null) WorkspaceFilesScope.outsideMessage(filesScope)
                else "Path is outside the connected remote directory: $originalPath",
            )
        if (protectBookStructure && SshRemotePaths.isProtectedBookStructureRelative(rel)) {
            throw IllegalArgumentException(
                "$originalPath is maintained by the app and cannot be modified directly with file tools.",
            )
        }
        return rel
    }

    private fun mirrorGuestPath(rel: String): String =
        if (rel.isEmpty()) "/workspace" else "/workspace/$rel"

    private fun mirrorMounts(mounts: WorkspaceMountSelection): WorkspaceMountSelection =
        WorkspaceMountSelection(exposedTargets = emptySet(), filesScope = mounts.filesScope)

    private fun <T> readBookRootfsAfterBestEffortPull(
        root: String,
        path: String,
        mounts: WorkspaceMountSelection,
        localOp: (cleanGuest: String, localMounts: WorkspaceMountSelection) -> T,
        mirrorOp: (mirrorRoot: String, mirrorGuestPath: String, mirrorMounts: WorkspaceMountSelection) -> T,
    ): T {
        val route = SshRemotePaths.classifyLocalMountBeforeSsh(path, mounts, localBackend::hasBoundAgentMount)
        val cleanGuest = when (route) {
            is SshRemotePaths.LocalMountClassification.Rejected -> throw IllegalArgumentException(route.message)
            is SshRemotePaths.LocalMountClassification.PhoneLocalReadOnly ->
                return localOp(route.cleanGuest, remoteLocalMountSelection(mounts))
            is SshRemotePaths.LocalMountClassification.ProceedRemote -> route.cleanGuest
        }
        // Lightweight pre-check on current target before acquiring lock / touching network (zero pull on invalid path).
        requireValidRemoteGuest(pool.requireTarget(root).config.remotePath, cleanGuest, path, mounts.filesScope)
        var changed = false
        return try {
            withSyncLock(root) {
                val pull = pullBestEffortUnlocked(
                    root = root,
                    preWalkValidate = { actualTarget ->
                        requireValidRemoteGuest(actualTarget.config.remotePath, cleanGuest, path, mounts.filesScope)
                    },
                )
                changed = pull.changed
                val rel = requireValidRemoteGuest(pull.activeRemoteBase, cleanGuest, path, mounts.filesScope)
                mirrorOp(mirror(root), mirrorGuestPath(rel), mirrorMounts(mounts))
            }
        } finally {
            if (changed) {
                runCatching { onRemotePulled?.invoke(root) }
            }
        }
    }

    // ---- rootfs* (Agent tools on book workspace) ------------------------------------------------

    override fun rootfsFileSize(root: String, path: String, mounts: WorkspaceMountSelection): Long =
        readBookRootfsAfterBestEffortPull(
            root = root,
            path = path,
            mounts = mounts,
            localOp = { cleanGuest, localMounts -> localBackend.rootfsFileSize(root, cleanGuest, localMounts) },
            mirrorOp = { mirrorRoot, mirrorGuest, mMounts -> localBackend.rootfsFileSize(mirrorRoot, mirrorGuest, mMounts) },
        )

    override fun exportRootfsFile(root: String, path: String, outputStream: OutputStream, mounts: WorkspaceMountSelection) {
        readBookRootfsAfterBestEffortPull(
            root = root,
            path = path,
            mounts = mounts,
            localOp = { cleanGuest, localMounts -> localBackend.exportRootfsFile(root, cleanGuest, outputStream, localMounts) },
            mirrorOp = { mirrorRoot, mirrorGuest, mMounts -> localBackend.exportRootfsFile(mirrorRoot, mirrorGuest, outputStream, mMounts) },
        )
    }

    override fun openRootfsFileBounded(root: String, path: String, maxBytes: Long, mounts: WorkspaceMountSelection): InputStream =
        readBookRootfsAfterBestEffortPull(
            root = root,
            path = path,
            mounts = mounts,
            localOp = { cleanGuest, localMounts -> localBackend.openRootfsFileBounded(root, cleanGuest, maxBytes, localMounts) },
            mirrorOp = { mirrorRoot, mirrorGuest, mMounts ->
                val bytes = localBackend.openRootfsFileBounded(mirrorRoot, mirrorGuest, maxBytes, mMounts).use { it.readBytes() }
                ByteArrayInputStream(bytes)
            },
        )

    override fun rootfsStat(root: String, path: String, mounts: WorkspaceMountSelection): WorkspacePathInfo =
        readBookRootfsAfterBestEffortPull(
            root = root,
            path = path,
            mounts = mounts,
            localOp = { cleanGuest, localMounts -> localBackend.rootfsStat(root, cleanGuest, localMounts) },
            mirrorOp = { mirrorRoot, mirrorGuest, mMounts ->
                localBackend.rootfsStat(mirrorRoot, mirrorGuest, mMounts).copy(path = path)
            },
        )

    override fun resolveRootfsFile(root: String, path: String, mounts: WorkspaceMountSelection): File? {
        val route = runCatching {
            SshRemotePaths.classifyLocalMountBeforeSsh(path, mounts, localBackend::hasBoundAgentMount)
        }.getOrNull() ?: return null
        return when (route) {
            is SshRemotePaths.LocalMountClassification.Rejected -> null
            is SshRemotePaths.LocalMountClassification.PhoneLocalReadOnly ->
                localBackend.resolveRootfsFile(root, route.cleanGuest, remoteLocalMountSelection(mounts))
            is SshRemotePaths.LocalMountClassification.ProceedRemote -> withSyncLock(root) {
                val target = runCatching { pool.requireTarget(root) }.getOrNull() ?: return@withSyncLock null
                val state = loadState(root)
                val matchesEndpoint = state.endpointKey == endpointKeyOf(target.config) &&
                    state.remoteBase == target.config.remotePath
                if (!matchesEndpoint) return@withSyncLock null
                val rel = runCatching {
                    SshRemotePaths.resolveRemoteRelativeFromNormalizedGuest(
                        target.config.remotePath,
                        route.cleanGuest,
                        mounts.filesScope,
                    )
                }.getOrNull() ?: return@withSyncLock null
                localBackend.resolveRootfsFile(mirror(root), mirrorGuestPath(rel), mirrorMounts(mounts))
            }
        }
    }

    override fun listRootfs(root: String, path: String, mounts: WorkspaceMountSelection): List<WorkspaceFileEntry> =
        readBookRootfsAfterBestEffortPull(
            root = root,
            path = path,
            mounts = mounts,
            localOp = { cleanGuest, localMounts -> localBackend.listRootfs(root, cleanGuest, localMounts) },
            mirrorOp = { mirrorRoot, mirrorGuest, mMounts ->
                val prefix = path.replace('\\', '/').trimEnd('/').ifBlank { "" }
                localBackend.listRootfs(mirrorRoot, mirrorGuest, mMounts).map { entry ->
                    val abs = if (prefix.isEmpty() || prefix == "/") "/${entry.name}" else "$prefix/${entry.name}"
                    entry.copy(path = abs)
                }
            },
        )

    override fun writeRootfsText(
        root: String,
        path: String,
        text: String,
        overwrite: Boolean,
        mounts: WorkspaceMountSelection,
        createMissingParents: Boolean,
    ): WorkspaceFileEntry {
        val route = SshRemotePaths.classifyLocalMountBeforeSsh(path, mounts, localBackend::hasBoundAgentMount)
        val cleanGuest = when (route) {
            is SshRemotePaths.LocalMountClassification.Rejected -> throw IllegalArgumentException(route.message)
            is SshRemotePaths.LocalMountClassification.PhoneLocalReadOnly ->
                throw IllegalArgumentException("Phone-local mount is read-only on remote workspaces: $path")
            is SshRemotePaths.LocalMountClassification.ProceedRemote -> route.cleanGuest
        }
        // Zero-pull pre-check on current target
        val preRel = requireValidRemoteGuest(
            pool.requireTarget(root).config.remotePath,
            cleanGuest,
            path,
            mounts.filesScope,
            protectBookStructure = true,
        )
        require(preRel.isNotEmpty()) { "Refusing to write workspace root: $path" }
        ensureTextWithinSyncLimit(text, path)

        var pulledChanged = false
        return try {
            withSyncLock(root) {
                localBackend.ensureWorkspace(mirror(root))
                val pull = syncPullUnlocked(
                    root = root,
                    requireManifest = false,
                    failIfOffline = true,
                    preWalkValidate = { actualTarget ->
                        val validatedRel = requireValidRemoteGuest(
                            actualTarget.config.remotePath,
                            cleanGuest,
                            path,
                            mounts.filesScope,
                            protectBookStructure = true,
                        )
                        require(validatedRel.isNotEmpty()) { "Refusing to write workspace root: $path" }
                    },
                )
                pulledChanged = pull.changed
                val activeRemoteBase = pull.remotePath ?: pool.requireTarget(root).config.remotePath
                val rel = requireValidRemoteGuest(
                    activeRemoteBase,
                    cleanGuest,
                    path,
                    mounts.filesScope,
                    protectBookStructure = true,
                )
                require(rel.isNotEmpty()) { "Refusing to write workspace root: $path" }

                val filesDir = localBackend.filesDir(mirror(root))
                val before = snapshotLocalTree(root, filesDir)
                val backup = captureSingleFileBackup(root, filesDir, rel)
                val remoteMutationAttempted = java.util.concurrent.atomic.AtomicBoolean(false)
                try {
                    val result = localBackend.writeRootfsText(
                        mirror(root),
                        mirrorGuestPath(rel),
                        text,
                        overwrite,
                        mirrorMounts(mounts),
                    )
                    val after = snapshotLocalTree(root, filesDir)
                    pushLocalDiffUnlocked(
                        root = root,
                        filesDir = filesDir,
                        before = before,
                        after = after,
                        expectedEndpointKey = pull.endpointKey,
                        expectedRemotePath = pull.remotePath,
                        writeGuard = BookWritePushGuard(
                            filesScope = mounts.filesScope,
                            protectBookStructure = true,
                        ),
                        remoteMutationAttempted = remoteMutationAttempted,
                    )
                    val normalizedDisplay = path.replace('\\', '/').trimEnd('/')
                    result.copy(path = path, name = normalizedDisplay.substringAfterLast('/').ifBlank { "/" })
                } catch (t: Throwable) {
                    if (!remoteMutationAttempted.get()) {
                        try {
                            backup.restore()
                        } catch (restoreErr: Throwable) {
                            t.addSuppressed(restoreErr)
                            invalidateMirrorOfflineEligibilityUnlocked(root)
                        }
                    } else {
                        val reconciled = runCatching {
                            syncPullUnlocked(root, requireManifest = false, failIfOffline = false)
                        }.getOrNull()
                        if (reconciled == null || reconciled.endpointKey == null) {
                            invalidateMirrorOfflineEligibilityUnlocked(root)
                        }
                    }
                    throw t
                } finally {
                    backup.cleanup()
                }
            }
        } finally {
            if (pulledChanged) {
                runCatching { onRemotePulled?.invoke(root) }
            }
        }
    }

    // ---- File mutations / search -----------------------------------------------------------------

    override fun deleteFile(root: String, path: String, recursive: Boolean, area: WorkspaceStorageArea): Boolean {
        if (area == WorkspaceStorageArea.LINUX) return false
        return writeThroughBlocking(root) { localBackend.deleteFile(mirror(root), path, recursive, area) }
    }

    override suspend fun deleteFiles(
        root: String,
        paths: List<String>,
        area: WorkspaceStorageArea,
    ): WorkspaceDeleteResult {
        if (area == WorkspaceStorageArea.LINUX) throw UnsupportedOperationException("Remote workspace has no local Linux area")
        return withWriteThrough(root, requireManifest = false) {
            localBackend.deleteFiles(mirror(root), paths, area)
        }
    }

    override fun moveFile(root: String, source: String, target: String, overwrite: Boolean): WorkspaceFileEntry =
        writeThroughBlocking(root) { localBackend.moveFile(mirror(root), source, target, overwrite) }

    override fun copyFile(root: String, source: String, target: String): WorkspaceFileEntry =
        writeThroughBlocking(root) { localBackend.copyFile(mirror(root), source, target) }

    override suspend fun transferFiles(
        sourceRoot: String,
        paths: List<String>,
        targetRoot: String,
        targetDir: String,
        mode: WorkspaceTransferMode,
        onProgress: (WorkspaceTransferProgress) -> Unit,
    ): WorkspaceTransferResult {
        require(sourceRoot == targetRoot) { "A remote book only transfers within itself" }
        return withWriteThrough(targetRoot, requireManifest = false) {
            localBackend.transferFiles(mirror(sourceRoot), paths, mirror(targetRoot), targetDir, mode, onProgress)
        }
    }

    override suspend fun importFromHost(
        sourceRoot: File,
        paths: List<String>,
        root: String,
        area: WorkspaceStorageArea,
        targetDir: String,
        onProgress: (WorkspaceTransferProgress) -> Unit,
    ): WorkspaceTransferResult = withWriteThrough(root, requireManifest = false) {
        localBackend.importFromHost(sourceRoot, paths, mirror(root), area, targetDir, onProgress)
    }

    override suspend fun importFolderFromHost(
        sourceDir: File,
        name: String,
        root: String,
        area: WorkspaceStorageArea,
        targetDir: String,
        onProgress: (WorkspaceTransferProgress) -> Unit,
    ): WorkspaceTransferItemResult = withWriteThrough(root, requireManifest = false) {
        localBackend.importFolderFromHost(sourceDir, name, mirror(root), area, targetDir, onProgress)
    }

    override fun glob(root: String, pattern: String, path: String): List<WorkspaceFileEntry> = readAfterBestEffortPull(root) {
        localBackend.glob(mirror(root), pattern, path)
    }

    override fun grep(
        root: String,
        query: String,
        path: String,
        regex: Boolean,
        ignoreCase: Boolean,
        includeGlob: String?,
    ): List<WorkspaceSearchMatch> = readAfterBestEffortPull(root) {
        localBackend.grep(mirror(root), query, path, regex, ignoreCase, includeGlob)
    }

    // ---- Command / Shell / Subprocess ------------------------------------------------------------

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
        // Lightweight pre-check before acquiring lock / pulling remote tree.
        SshRemotePaths.resolveRemoteCommandCwd(pool.requireTarget(root).config.remotePath, cwd, mounts.filesScope)
        val prePulled = withSyncLock(root) {
            localBackend.ensureWorkspace(mirror(root))
            syncPullUnlocked(
                root = root,
                requireManifest = false,
                failIfOffline = true,
                preWalkValidate = { actualTarget ->
                    SshRemotePaths.resolveRemoteCommandCwd(actualTarget.config.remotePath, cwd, mounts.filesScope)
                },
            ).changed
        }
        if (prePulled) runCatching { onRemotePulled?.invoke(root) }
        return try {
            sshBackend.executeCommand(root, command, cwd, timeoutMillis, stdin, mounts, shellCompatibilityMode)
        } finally {
            val postPulled = runCatching {
                withSyncLock(root) { syncPullUnlocked(root, requireManifest = false, failIfOffline = false).changed }
            }.getOrDefault(false)
            if (postPulled) runCatching { onRemotePulled?.invoke(root) }
        }
    }

    override fun installRootfs(root: String, url: String, onProgress: (RootfsInstallProgress) -> Unit) = Unit

    override fun openShell(root: String, request: WorkspaceShellRequest): WorkspacePty {
        val (prePulled, openGen) = withSyncLock(root) {
            localBackend.ensureWorkspace(mirror(root))
            val changed = syncPullUnlocked(root, requireManifest = false, failIfOffline = true).changed
            changed to rootGeneration(root)
        }
        if (prePulled) runCatching { onRemotePulled?.invoke(root) }
        val opened = pool.openShellChannel(root)
        val channel = opened.channel
        return try {
            val initialCwd = SshRemotePaths.joinRemote(opened.target.config.remotePath, request.mounts.filesScope.orEmpty())
            SshPtySession(
                channel = channel,
                connectChannel = opened::connect,
                releaseHandle = opened::release,
                initialCwd = initialCwd,
                rows = request.rows,
                columns = request.columns,
                extraEnv = request.extraEnv,
                onExitCallback = {
                    val postPulled = runCatching {
                        withSyncLock(root) {
                            // Guard against late exit callbacks recreating a deleted or unbound mirror directory.
                            if (rootGeneration(root) != openGen) return@withSyncLock false
                            syncPullUnlocked(root, requireManifest = false, failIfOffline = false).changed
                        }
                    }.getOrDefault(false)
                    if (postPulled) runCatching { onRemotePulled?.invoke(root) }
                },
                shellKind = opened.shellKind,
                requireInitialCwd = request.requireInitialCwd,
            )
        } catch (t: Throwable) {
            runCatching { channel.disconnect() }
            opened.release()
            throw t
        }
    }

    override fun openSubprocess(root: String, request: WorkspaceSubprocessRequest): WorkspaceSubprocess =
        sshBackend.openSubprocess(root, request)

    override fun supportsPersistentPosixShell(root: String): Boolean =
        sshBackend.supportsPersistentPosixShell(root)

    override fun nonPosixRemoteShellLabel(root: String): String? =
        sshBackend.nonPosixRemoteShellLabel(root)

    // ---- Sync engine internals -------------------------------------------------------------------

    private fun <T> writeThroughBlocking(root: String, block: () -> T): T {
        var pulledChanged = false
        return try {
            withSyncLock(root) {
                localBackend.ensureWorkspace(mirror(root))
                val pull = syncPullUnlocked(root, requireManifest = false, failIfOffline = true)
                pulledChanged = pull.changed
                val filesDir = localBackend.filesDir(mirror(root))
                val before = snapshotLocalTree(root, filesDir)
                val result = try {
                    val r = block()
                    val after = snapshotLocalTree(root, filesDir)
                    pushLocalDiffUnlocked(
                        root = root,
                        filesDir = filesDir,
                        before = before,
                        after = after,
                        expectedEndpointKey = pull.endpointKey,
                        expectedRemotePath = pull.remotePath,
                    )
                    r
                } catch (t: Throwable) {
                    val reconciled = runCatching {
                        syncPullUnlocked(root, requireManifest = false, failIfOffline = false)
                    }.getOrNull()
                    if (reconciled == null || reconciled.endpointKey == null) {
                        invalidateMirrorOfflineEligibilityUnlocked(root)
                    }
                    throw t
                }
                result
            }
        } finally {
            if (pulledChanged) {
                runCatching { onRemotePulled?.invoke(root) }
            }
        }
    }

    private fun <T> readAfterBestEffortPull(root: String, block: () -> T): T {
        var changed = false
        return try {
            withSyncLock(root) {
                changed = pullBestEffortUnlocked(root).changed
                block()
            }
        } finally {
            if (changed) {
                runCatching { onRemotePulled?.invoke(root) }
            }
        }
    }

    private fun pullBestEffortNotifying(root: String) {
        val changed = withSyncLock(root) { pullBestEffortUnlocked(root).changed }
        if (changed) {
            runCatching { onRemotePulled?.invoke(root) }
        }
    }

    private fun pullBestEffortUnlocked(
        root: String,
        preWalkValidate: ((SshTarget) -> Unit)? = null,
    ): PullBestEffortOutcome {
        localBackend.ensureWorkspace(mirror(root))
        val mirrorMutated = java.util.concurrent.atomic.AtomicBoolean(false)
        return try {
            val outcome = syncPullRawUnlocked(
                root = root,
                requireManifest = false,
                preWalkValidate = preWalkValidate,
                mirrorMutated = mirrorMutated,
            )
            PullBestEffortOutcome(
                changed = outcome.changed,
                activeRemoteBase = outcome.remotePath ?: pool.requireTarget(root).config.remotePath,
            )
        } catch (t: Throwable) {
            if (mirrorMutated.get()) {
                invalidateMirrorOfflineEligibilityUnlocked(root)
            }
            val confirmedDisconnect = !mirrorMutated.get() &&
                t is SshOperationException &&
                t.reason == SshOperationException.Reason.CONNECTION_FAILED &&
                t.transportDisconnect
            if (!confirmedDisconnect) {
                throw t
            }
            val target = runCatching { pool.requireTarget(root) }.getOrNull() ?: throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.FILE_IO_ERROR,
                t.message ?: "Remote PC connection failed",
                t,
            )
            val state = loadState(root)
            val mirrorMatchesEndpoint = state.remoteBase == target.config.remotePath &&
                state.endpointKey == endpointKeyOf(target.config) &&
                !localBackend.filesDir(mirror(root)).list().isNullOrEmpty()
            if (!mirrorMatchesEndpoint) {
                throw WorkspaceFileOperationException(
                    WorkspaceFileOperationException.FILE_IO_ERROR,
                    t.message ?: "Remote PC connection failed",
                    t,
                )
            }
            preWalkValidate?.invoke(target)
            PullBestEffortOutcome(changed = false, activeRemoteBase = target.config.remotePath)
        }
    }

    private fun endpointKeyOf(config: SshEndpointConfig): String =
        "${config.host.trim().lowercase()}:${config.port}:${config.username}:${config.trustedFingerprint.orEmpty()}"

    private fun syncPullUnlocked(
        root: String,
        requireManifest: Boolean,
        failIfOffline: Boolean,
        preWalkValidate: ((SshTarget) -> Unit)? = null,
    ): PullOutcome {
        val mirrorMutated = java.util.concurrent.atomic.AtomicBoolean(false)
        return try {
            syncPullRawUnlocked(
                root = root,
                requireManifest = requireManifest,
                preWalkValidate = preWalkValidate,
                mirrorMutated = mirrorMutated,
            )
        } catch (e: RemoteBookUninitializedException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            if (mirrorMutated.get()) invalidateMirrorOfflineEligibilityUnlocked(root)
            throw e
        } catch (t: Throwable) {
            if (mirrorMutated.get()) invalidateMirrorOfflineEligibilityUnlocked(root)
            if (failIfOffline) {
                if (t is WorkspaceFileOperationException) throw t
                throw WorkspaceFileOperationException(
                    WorkspaceFileOperationException.FILE_IO_ERROR,
                    t.message ?: "Remote PC connection failed",
                    t,
                )
            }
            PullOutcome(changed = false, endpointKey = null, remotePath = null)
        }
    }

    private fun syncPullRawUnlocked(
        root: String,
        requireManifest: Boolean,
        preWalkValidate: ((SshTarget) -> Unit)? = null,
        mirrorMutated: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false),
    ): PullOutcome {
        val filesDir = localBackend.filesDir(mirror(root))
        filesDir.mkdirs()
        return pool.withSftp(root) { sftp, target ->
            val endpointKey = endpointKeyOf(target.config)
            val baseSftp = sshBackend.sftpPath(target, "")
            val baseAttrs = sshBackend.statOrNull(sftp, baseSftp)
                ?: throw WorkspaceFileOperationException(
                    WorkspaceFileOperationException.FILE_NOT_FOUND,
                    "Remote directory does not exist: ${target.config.remotePath}",
                )
            require(baseAttrs.isDir) { "Remote path is not a directory: ${target.config.remotePath}" }

            // Validate request target/path/cwd on the actual SFTP target BEFORE walking the remote tree.
            preWalkValidate?.invoke(target)

            if (requireManifest) {
                val manifestRemote = sshBackend.sftpPath(target, MANIFEST_REL_PATH)
                val manifestAttrs = sshBackend.statOrNull(sftp, manifestRemote)
                if (manifestAttrs == null || !manifestAttrs.isReg) {
                    val localManifest = File(filesDir, MANIFEST_REL_PATH)
                    if (localManifest.exists()) {
                        mirrorMutated.set(true)
                        localManifest.delete()
                    }
                    throw RemoteBookUninitializedException()
                }
            }

            val localMirrorPaths = listLocalMirrorPaths(filesDir)
            // First sync, or the PC endpoint/folder changed: converge local mirror without wiping history.
            val prevState = loadState(root).takeIf {
                it.remoteBase == target.config.remotePath && it.endpointKey == endpointKey
            } ?: RemoteSyncState(
                remoteBase = target.config.remotePath,
                endpointKey = endpointKey,
                entries = localMirrorPaths.mapValues { SyncedEntry(isDirectory = it.value) },
            )

            val remoteEntries = LinkedHashMap<String, RemoteVisitedEntry>()
            var maxMtime = 0
            fun walk(relDir: String, sftpDir: String) {
                val children = sshBackend.listRemoteRaw(sftp, sftpDir)
                for (child in children) {
                    val name = child.filename
                    if (name == "." || name == ".." || name == ".git" || name == "node_modules") continue
                    if (name.startsWith(".l2s.") || name.startsWith(".rikkihub-tmp-")) continue
                    if (child.attrs.isLink) continue
                    val childRel = if (relDir.isEmpty()) name else "$relDir/$name"
                    val childSftp = "${sftpDir.trimEnd('/')}/$name"
                    if (child.attrs.isDir) {
                        remoteEntries[childRel] = RemoteVisitedEntry(true, child.attrs)
                        walk(childRel, childSftp)
                    } else if (child.attrs.isReg) {
                        if (child.attrs.mTime > maxMtime) maxMtime = child.attrs.mTime
                        remoteEntries[childRel] = RemoteVisitedEntry(false, child.attrs)
                    }
                }
            }
            walk("", baseSftp)

            var changed = false
            val nextEntries = LinkedHashMap<String, SyncedEntry>()
            val tempRoot = localBackend.filesDir(mirror(root)).parentFile?.let { File(it, "tmp") }?.apply { mkdirs() }

            // 1. Delete local entries (both previously tracked and unpushed orphans) absent on the PC.
            val cleanupPaths = LinkedHashSet<String>(prevState.entries.size + localMirrorPaths.size).apply {
                addAll(prevState.entries.keys)
                addAll(localMirrorPaths.keys)
            }
            for (trackedPath in cleanupPaths.sortedByDescending { it.length }) {
                if (trackedPath !in remoteEntries) {
                    val localFile = File(filesDir, trackedPath)
                    if (Files.exists(localFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        mirrorMutated.set(true)
                        if (removeLocalEntryNoFollow(localFile, checkpointFiles = true)) {
                            changed = true
                        }
                    }
                }
            }

            // 2a. Create directories (shallowest first), clearing any conflicting local file/symlink.
            for ((rel, visited) in remoteEntries.entries.filter { it.value.isDirectory }.sortedBy { it.key.length }) {
                val localFile = File(filesDir, rel)
                val localPath = localFile.toPath()
                if (Files.exists(localPath, LinkOption.NOFOLLOW_LINKS)) {
                    if (Files.isSymbolicLink(localPath) || !Files.isDirectory(localPath, LinkOption.NOFOLLOW_LINKS)) {
                        mirrorMutated.set(true)
                        if (Files.isRegularFile(localPath, LinkOption.NOFOLLOW_LINKS)) {
                            beforeReplace(localFile)
                        }
                        if (!Files.deleteIfExists(localPath) && Files.exists(localPath, LinkOption.NOFOLLOW_LINKS)) {
                            throw IOException("Failed to remove conflicting local file before creating directory: $rel")
                        }
                        if (!localFile.mkdirs() && !localFile.isDirectory) {
                            throw IOException("Failed to create local directory: $rel")
                        }
                        changed = true
                    }
                } else {
                    mirrorMutated.set(true)
                    if (!localFile.mkdirs() && !localFile.isDirectory) {
                        throw IOException("Failed to create local directory: $rel")
                    }
                    changed = true
                }
                nextEntries[rel] = SyncedEntry(isDirectory = true, remoteMtimeSec = visited.attrs.mTime)
            }

            // 2b. Download changed/new/racy/locally-diverged files via streaming temp file before mutating mirror.
            for ((rel, visited) in remoteEntries.entries.filter { !it.value.isDirectory }) {
                val localFile = File(filesDir, rel)
                val localPath = localFile.toPath()
                val prev = prevState.entries[rel]

                if (visited.attrs.size > MAX_SYNC_FILE_BYTES) {
                    if (prev?.skippedLarge != true) {
                        runCatching {
                            android.util.Log.w(
                                TAG,
                                "Skipping remote book file exceeding ${MAX_SYNC_FILE_BYTES / (1024 * 1024)} MiB sync limit: $rel (${visited.attrs.size} bytes)",
                            )
                        }
                    }
                    if (Files.isRegularFile(localPath, LinkOption.NOFOLLOW_LINKS)) {
                        mirrorMutated.set(true)
                        if (removeLocalEntryNoFollow(localFile, checkpointFiles = true)) {
                            changed = true
                        }
                    }
                    nextEntries[rel] = SyncedEntry(
                        isDirectory = false,
                        remoteSize = visited.attrs.size,
                        remoteMtimeSec = visited.attrs.mTime,
                        localSha256 = null,
                        skippedLarge = true,
                    )
                    continue
                }

                val localExists = Files.isRegularFile(localPath, LinkOption.NOFOLLOW_LINKS)
                // Propagate local I/O failures from hashing instead of swallowing them before a later disconnect.
                val localSha = if (localExists) hashLocalFile(root, rel, localFile) else null
                val isRacy = prevState.anchorMtimeSec > 0 && visited.attrs.mTime >= prevState.anchorMtimeSec - 2
                val unchangedMeta = localExists && prev != null && !prev.isDirectory && !prev.skippedLarge &&
                    prev.remoteSize == visited.attrs.size && prev.remoteMtimeSec == visited.attrs.mTime && !isRacy &&
                    prev.localSha256 != null && localSha == prev.localSha256

                if (unchangedMeta) {
                    nextEntries[rel] = prev
                    continue
                }

                val (downloadedTmp, remoteSha) = downloadRemoteToTempFile(
                    sftp = sftp,
                    sftpFile = sshBackend.sftpPath(target, rel),
                    expectedSize = visited.attrs.size,
                    tempDir = tempRoot ?: filesDir.parentFile,
                )
                try {
                    if (Files.isSymbolicLink(localPath)) {
                        mirrorMutated.set(true)
                        Files.delete(localPath)
                        moveTempFileIntoMirror(downloadedTmp, localFile)
                        changed = true
                    } else if (Files.isDirectory(localPath, LinkOption.NOFOLLOW_LINKS)) {
                        mirrorMutated.set(true)
                        removeLocalSubtreeNoFollow(localFile, checkpointFiles = true)
                        moveTempFileIntoMirror(downloadedTmp, localFile)
                        changed = true
                    } else if (remoteSha != localSha) {
                        mirrorMutated.set(true)
                        if (localExists) beforeReplace(localFile)
                        moveTempFileIntoMirror(downloadedTmp, localFile)
                        changed = true
                    } else {
                        downloadedTmp.delete()
                    }
                } finally {
                    if (downloadedTmp.exists()) downloadedTmp.delete()
                }
                nextEntries[rel] = SyncedEntry(
                    isDirectory = false,
                    remoteSize = visited.attrs.size,
                    remoteMtimeSec = visited.attrs.mTime,
                    localSha256 = remoteSha,
                )
                recordObservedFile(root, rel, endpointKey, target.config.remotePath, visited.attrs.size, visited.attrs.mTime, remoteSha)
            }

            saveState(root, RemoteSyncState(target.config.remotePath, maxMtime, nextEntries, endpointKey))
            PullOutcome(changed = changed, endpointKey = endpointKey, remotePath = target.config.remotePath)
        }
    }

    private fun pushLocalDiffUnlocked(
        root: String,
        filesDir: File,
        before: LocalTreeSnapshot,
        after: LocalTreeSnapshot,
        expectedEndpointKey: String? = null,
        expectedRemotePath: String? = null,
        writeGuard: BookWritePushGuard? = null,
        remoteMutationAttempted: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false),
    ) {
        val addedOrChangedFiles = after.files.filter { (path, fp) -> before.files[path]?.sha256 != fp.sha256 }
        val deletedFiles = before.files.keys - after.files.keys
        val addedDirs = after.dirs - before.dirs
        val deletedDirs = before.dirs - after.dirs

        if (addedOrChangedFiles.isEmpty() && deletedFiles.isEmpty() && addedDirs.isEmpty() && deletedDirs.isEmpty()) {
            return
        }

        // Pre-validate every changed file against the 16 MiB sync cap BEFORE making ANY remote mutation.
        for ((rel, fp) in addedOrChangedFiles) {
            val localFile = File(filesDir, rel)
            val actualSize = if (localFile.isFile) localFile.length() else fp.size
            if (fp.size > MAX_SYNC_FILE_BYTES || actualSize > MAX_SYNC_FILE_BYTES) {
                throw WorkspaceFileOperationException(
                    WorkspaceFileOperationException.CONTENT_TOO_LARGE,
                    "File exceeds ${MAX_SYNC_FILE_BYTES / (1024 * 1024)} MB remote book sync limit: $rel",
                )
            }
        }

        try {
            pool.withSftp(root) { sftp, target ->
                val endpointKey = endpointKeyOf(target.config)
                if ((expectedEndpointKey != null && endpointKey != expectedEndpointKey) ||
                    (expectedRemotePath != null && target.config.remotePath != expectedRemotePath)
                ) {
                    throw WorkspaceFileOperationException(
                        WorkspaceFileOperationException.FILE_IO_ERROR,
                        "Remote workspace endpoint changed during sync",
                    )
                }
                val loadedState = loadState(root)
                val currentState = loadedState.takeIf {
                    it.remoteBase == target.config.remotePath && it.endpointKey == endpointKey
                } ?: RemoteSyncState(target.config.remotePath, endpointKey = endpointKey)
                val nextEntries = currentState.entries.toMutableMap()
                var maxMtime = currentState.anchorMtimeSec
                var stateChanged = false
                var primaryError: Throwable? = null

                fun checkNotSkippedLarge(rel: String) {
                    if (currentState.entries[rel]?.skippedLarge == true) {
                        throw WorkspaceFileOperationException(
                            WorkspaceFileOperationException.CONTENT_TOO_LARGE,
                            "Remote file exceeds sync size limit and cannot be overwritten: $rel",
                        )
                    }
                }
                for (p in addedDirs) checkNotSkippedLarge(p)
                for (p in addedOrChangedFiles.keys) checkNotSkippedLarge(p)
                for (p in deletedFiles) checkNotSkippedLarge(p)
                for (p in deletedDirs) checkNotSkippedLarge(p)

                // Guard remote push paths BEFORE any remote SFTP mutation (protectBookStructure runs even when filesScope == null).
                if (writeGuard != null && (writeGuard.protectBookStructure || writeGuard.filesScope != null)) {
                    val baseSftp = sshBackend.sftpPath(target, "")
                    val canonicalBase = sshBackend.normalizeCanonicalSftpPath(sftp.realpath(baseSftp))
                    val canonicalAnchor = if (writeGuard.filesScope != null) {
                        sshBackend.verifyTrustedScopeDir(sftp, target, writeGuard.filesScope)
                    } else {
                        canonicalBase
                    }
                    val allAffected = LinkedHashSet<String>().apply {
                        addAll(addedDirs)
                        addAll(addedOrChangedFiles.keys)
                        addAll(deletedFiles)
                        addAll(deletedDirs)
                    }
                    for (rel in allAffected) {
                        if (writeGuard.filesScope != null) {
                            require(WorkspaceFilesScope.contains(writeGuard.filesScope, rel)) {
                                WorkspaceFilesScope.outsideMessage(writeGuard.filesScope)
                            }
                        }
                        if (writeGuard.protectBookStructure && SshRemotePaths.isProtectedBookStructureRelative(rel)) {
                            throw IllegalArgumentException("Refusing to modify app-maintained book metadata: $rel")
                        }
                        val segments = rel.split('/').filter { it.isNotEmpty() && it != "." }
                        var curRel = ""
                        var lastExistingCanonicalRel = ""
                        var matchedSegments = 0
                        for (segment in segments) {
                            curRel = if (curRel.isEmpty()) segment else "$curRel/$segment"
                            val curSftp = sshBackend.sftpPath(target, curRel)
                            val attrs = sshBackend.lstatOrNull(sftp, curSftp) ?: break
                            if (attrs.isLink) {
                                throw WorkspaceFileOperationException(
                                    WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED,
                                    "Remote path contains symbolic link: $curRel",
                                )
                            }
                            val curCanonical = sshBackend.normalizeCanonicalSftpPath(sftp.realpath(curSftp))
                            if (!sshBackend.isWithinCanonicalDir(curCanonical, canonicalBase)) {
                                throw IllegalArgumentException("Remote path escapes workspace root: $curRel")
                            }
                            if (writeGuard.filesScope != null &&
                                WorkspaceFilesScope.contains(writeGuard.filesScope, curRel) &&
                                !sshBackend.isWithinCanonicalDir(curCanonical, canonicalAnchor)
                            ) {
                                throw IllegalArgumentException(WorkspaceFilesScope.outsideMessage(writeGuard.filesScope))
                            }
                            lastExistingCanonicalRel = sshBackend.relativePathUnderCanonical(curCanonical, canonicalBase)
                            matchedSegments++
                        }
                        if (writeGuard.protectBookStructure) {
                            val remainingTail = segments.drop(matchedSegments)
                            val effectiveCanonicalTargetRel = buildList {
                                if (lastExistingCanonicalRel.isNotEmpty()) add(lastExistingCanonicalRel)
                                addAll(remainingTail)
                            }.joinToString("/")
                            if (SshRemotePaths.isProtectedBookStructureRelative(effectiveCanonicalTargetRel)) {
                                throw IllegalArgumentException("Refusing to modify app-maintained book metadata: $rel")
                            }
                        }
                    }
                }

                // Mark BEFORE the very first remote SFTP mutation request so a mid-write disconnect
                // never rolls back the local mirror to stale bytes while keeping offline-read eligibility.
                remoteMutationAttempted.set(true)

                val handledDeletedFiles = HashSet<String>()
                val handledDeletedDirs = HashSet<String>()
                val handledAddedDirs = HashSet<String>()
                val handledAddedFiles = HashSet<String>()

                try {
                    // 1. File -> Directory swaps: atomically rename old remote file aside, mkdir, then drop backup.
                    val fileToDirSwaps = deletedFiles.filter { f ->
                        f in addedDirs ||
                            addedDirs.any { it.startsWith("$f/") } ||
                            addedOrChangedFiles.keys.any { it.startsWith("$f/") }
                    }.sortedBy { it.length }
                    for (fileRel in fileToDirSwaps) {
                        val sftpTarget = sshBackend.sftpPath(target, fileRel)
                        val attrs = sshBackend.lstatOrNull(sftp, sftpTarget)
                        if (attrs != null && !attrs.isDir && sshBackend.isListedExactly(sftp, sftpTarget)) {
                            val backup = sshBackend.siblingTemp(sftpTarget)
                            sftp.rename(SshRemotePaths.sftpLiteral(sftpTarget), SshRemotePaths.sftpLiteral(backup))
                            try {
                                sftp.mkdir(SshRemotePaths.sftpLiteral(sftpTarget))
                            } catch (t: Throwable) {
                                runCatching { sftp.rename(SshRemotePaths.sftpLiteral(backup), SshRemotePaths.sftpLiteral(sftpTarget)) }
                                throw t
                            }
                            runCatching { sftp.rm(SshRemotePaths.sftpLiteral(backup)) }
                            val dirAttrs = sshBackend.statOrNull(sftp, sftpTarget)
                            nextEntries[fileRel] = SyncedEntry(isDirectory = true, remoteMtimeSec = dirAttrs?.mTime ?: 0)
                            if (fileRel in addedDirs) handledAddedDirs += fileRel
                            stateChanged = true
                        }
                        handledDeletedFiles += fileRel
                    }

                    // 2. Case-only directory renames (e.g., OldDir -> oldDir on case-insensitive PC).
                    val addedDirsByLower = addedDirs.filterNot { it in handledAddedDirs }.associateBy { it.lowercase() }
                    for (oldDir in deletedDirs.sortedBy { it.length }) {
                        val newDir = addedDirsByLower[oldDir.lowercase()] ?: continue
                        if (newDir == oldDir) continue
                        val oldSftp = sshBackend.sftpPath(target, oldDir)
                        val newSftp = sshBackend.sftpPath(target, newDir)
                        if (sshBackend.lstatOrNull(sftp, oldSftp)?.isDir == true && sshBackend.isListedExactly(sftp, oldSftp)) {
                            val tmpSftp = sshBackend.siblingTemp(oldSftp)
                            sftp.rename(SshRemotePaths.sftpLiteral(oldSftp), SshRemotePaths.sftpLiteral(tmpSftp))
                            try {
                                sftp.rename(SshRemotePaths.sftpLiteral(tmpSftp), SshRemotePaths.sftpLiteral(newSftp))
                            } catch (t: Throwable) {
                                runCatching { sftp.rename(SshRemotePaths.sftpLiteral(tmpSftp), SshRemotePaths.sftpLiteral(oldSftp)) }
                                throw t
                            }
                            val attrs = sshBackend.statOrNull(sftp, newSftp)
                            nextEntries.remove(oldDir)
                            nextEntries[newDir] = SyncedEntry(isDirectory = true, remoteMtimeSec = attrs?.mTime ?: 0)
                            stateChanged = true
                        }
                        handledDeletedDirs += oldDir
                        handledAddedDirs += newDir
                    }

                    // 3. Directory -> File swaps: stage upload FIRST, then remove mirrored children and swap atomically.
                    val dirToFileSwaps = deletedDirs.filter { d ->
                        d !in handledDeletedDirs && d in addedOrChangedFiles.keys
                    }.sortedBy { it.length }
                    for (dirRel in dirToFileSwaps) {
                        val localFile = File(filesDir, dirRel)
                        val fp = addedOrChangedFiles.getValue(dirRel)
                        val sftpTarget = sshBackend.sftpPath(target, dirRel)
                        val parentSftp = sftpTarget.substringBeforeLast('/', "/")
                        // Stage temp file BEFORE touching existing remote directory children so upload failure leaves PC intact.
                        val staged = if (localFile.isFile) {
                            sshBackend.stageLocalFileUpload(
                                sftp = sftp,
                                parentDir = parentSftp,
                                rel = dirRel,
                                localFile = localFile,
                                maxBytes = MAX_SYNC_FILE_BYTES,
                                expectedSize = fp.size,
                                expectedSha256 = fp.sha256,
                            )
                        } else null
                        try {
                            val childDelFiles = deletedFiles.filter { it !in handledDeletedFiles && it.startsWith("$dirRel/") }
                            for (childFile in childDelFiles) {
                                removeRemoteFileChecked(sftp, sshBackend.sftpPath(target, childFile))
                                nextEntries.remove(childFile)
                                handledDeletedFiles += childFile
                                stateChanged = true
                            }
                            val childDelDirs = deletedDirs
                                .filter { it !in handledDeletedDirs && it.startsWith("$dirRel/") }
                                .sortedByDescending { it.length }
                            for (childDir in childDelDirs) {
                                removeRemoteEmptyDirChecked(sftp, sshBackend.sftpPath(target, childDir), childDir)
                                nextEntries.remove(childDir)
                                handledDeletedDirs += childDir
                                stateChanged = true
                            }
                            if (staged != null) {
                                val attrs = sshBackend.lstatOrNull(sftp, sftpTarget)
                                if (attrs != null && attrs.isDir) {
                                    ensureRemoteDirEmpty(sftp, sftpTarget, dirRel)
                                    val entry = atomicSwapDirWithStagedFile(sftp, sftpTarget, dirRel, staged)
                                    val mtimeSec = (entry.updatedAt / 1000L).toInt()
                                    if (mtimeSec > maxMtime) maxMtime = mtimeSec
                                    nextEntries[dirRel] = SyncedEntry(
                                        isDirectory = false,
                                        remoteSize = entry.sizeBytes,
                                        remoteMtimeSec = mtimeSec,
                                        localSha256 = fp.sha256,
                                    )
                                    handledAddedFiles += dirRel
                                    handledDeletedDirs += dirRel
                                    stateChanged = true
                                } else {
                                    runCatching { sftp.rm(SshRemotePaths.sftpLiteral(staged.tmpPath)) }
                                    handledDeletedDirs += dirRel
                                }
                            } else {
                                handledDeletedDirs += dirRel
                            }
                        } catch (t: Throwable) {
                            if (staged != null) runCatching { sftp.rm(SshRemotePaths.sftpLiteral(staged.tmpPath)) }
                            throw t
                        }
                    }

                    // 4. Detect case-only file renames so each upload moves its old casing aside atomically.
                    val caseOldByNew = LinkedHashMap<String, String>() // newRel -> oldRel
                    val addedFilesByLower = addedOrChangedFiles.keys
                        .filterNot { it in handledAddedFiles }
                        .associateBy { it.lowercase() }
                    for (oldFile in deletedFiles) {
                        if (oldFile in handledDeletedFiles) continue
                        val newFile = addedFilesByLower[oldFile.lowercase()] ?: continue
                        if (newFile == oldFile) continue
                        caseOldByNew[newFile] = oldFile
                        handledDeletedFiles += oldFile
                    }

                    // 5. Create remaining new directories (shallowest first).
                    for (dirRel in addedDirs.filterNot { it in handledAddedDirs }.sortedBy { it.length }) {
                        val sftpDir = sshBackend.sftpPath(target, dirRel)
                        sshBackend.ensureDirs(sftp, sftpDir)
                        val attrs = sshBackend.statOrNull(sftp, sftpDir)
                        nextEntries[dirRel] = SyncedEntry(isDirectory = true, remoteMtimeSec = attrs?.mTime ?: 0)
                        stateChanged = true
                    }

                    // 6. Upload remaining new/modified files via streaming upload (no full-file heap allocation).
                    for ((fileRel, fp) in addedOrChangedFiles.entries.filterNot { it.key in handledAddedFiles }.sortedBy { it.key }) {
                        val localFile = File(filesDir, fileRel)
                        if (!localFile.isFile) continue
                        val oldCaseRel = caseOldByNew[fileRel]
                        var caseBackup: Pair<String, String>? = null
                        try {
                            val parentRel = fileRel.substringBeforeLast('/', "")
                            if (parentRel.isNotEmpty()) {
                                sshBackend.ensureDirs(sftp, sshBackend.sftpPath(target, parentRel))
                            }
                            if (oldCaseRel != null) {
                                val oldSftp = sshBackend.sftpPath(target, oldCaseRel)
                                if (sshBackend.lstatOrNull(sftp, oldSftp) != null && sshBackend.isListedExactly(sftp, oldSftp)) {
                                    val backup = sshBackend.siblingTemp(oldSftp)
                                    sftp.rename(SshRemotePaths.sftpLiteral(oldSftp), SshRemotePaths.sftpLiteral(backup))
                                    caseBackup = oldSftp to backup
                                }
                            }
                            val sftpTarget = sshBackend.sftpPath(target, fileRel)
                            val entry = sshBackend.atomicPutLocalFile(
                                sftp = sftp,
                                sftpTarget = sftpTarget,
                                rel = fileRel,
                                localFile = localFile,
                                maxBytes = MAX_SYNC_FILE_BYTES,
                                expectedSize = fp.size,
                                expectedSha256 = fp.sha256,
                            )
                            val mtimeSec = (entry.updatedAt / 1000L).toInt()
                            if (mtimeSec > maxMtime) maxMtime = mtimeSec
                            if (oldCaseRel != null) nextEntries.remove(oldCaseRel)
                            nextEntries[fileRel] = SyncedEntry(
                                isDirectory = false,
                                remoteSize = entry.sizeBytes,
                                remoteMtimeSec = mtimeSec,
                                localSha256 = fp.sha256,
                            )
                            recordObservedFile(root, fileRel, endpointKey, target.config.remotePath, entry.sizeBytes, mtimeSec, fp.sha256)
                            stateChanged = true
                            if (caseBackup != null) {
                                runCatching { sftp.rm(SshRemotePaths.sftpLiteral(caseBackup.second)) }
                            }
                        } catch (t: Throwable) {
                            if (caseBackup != null) {
                                runCatching {
                                    sftp.rename(SshRemotePaths.sftpLiteral(caseBackup.second), SshRemotePaths.sftpLiteral(caseBackup.first))
                                }
                            }
                            throw t
                        }
                    }

                    // 7. Delete remaining deleted files (strictly checking exact casing; no swallowed errors).
                    for (fileRel in deletedFiles.filterNot { it in handledDeletedFiles }.sortedByDescending { it.length }) {
                        removeRemoteFileChecked(sftp, sshBackend.sftpPath(target, fileRel))
                        nextEntries.remove(fileRel)
                        stateChanged = true
                    }

                    // 8. Delete remaining deleted directories (deepest first; rmdir only, never rm -rf unsynced PC files).
                    for (dirRel in deletedDirs.filterNot { it in handledDeletedDirs }.sortedByDescending { it.length }) {
                        removeRemoteEmptyDirChecked(sftp, sshBackend.sftpPath(target, dirRel), dirRel)
                        nextEntries.remove(dirRel)
                        stateChanged = true
                    }
                } catch (t: Throwable) {
                    primaryError = t
                    throw t
                } finally {
                    val err = primaryError
                    if (err == null) {
                        saveState(root, RemoteSyncState(target.config.remotePath, maxMtime, nextEntries, endpointKey))
                    } else if (stateChanged) {
                        try {
                            saveState(root, RemoteSyncState(target.config.remotePath, maxMtime, nextEntries, endpointKey))
                        } catch (saveErr: Throwable) {
                            err.addSuppressed(saveErr)
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: WorkspaceFileOperationException) {
            throw e
        } catch (e: Exception) {
            throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.FILE_IO_ERROR,
                e.message ?: "Remote PC sync push failed",
                e,
            )
        }
    }

    private fun removeRemoteFileChecked(sftp: ChannelSftp, sftpTarget: String) {
        val attrs = sshBackend.lstatOrNull(sftp, sftpTarget) ?: return
        if (!sshBackend.isListedExactly(sftp, sftpTarget)) return
        if (attrs.isDir && !attrs.isLink) {
            throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.FILE_IO_ERROR,
                "Expected file but found directory on remote PC: $sftpTarget",
            )
        }
        try {
            sftp.rm(SshRemotePaths.sftpLiteral(sftpTarget))
        } catch (e: SftpException) {
            if (e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) throw e
        }
    }

    private fun ensureRemoteDirEmpty(sftp: ChannelSftp, sftpDir: String, dirRel: String) {
        val remaining = sshBackend.listRemoteRaw(sftp, sftpDir)
            .filter { it.filename != "." && it.filename != ".." }
        if (remaining.isNotEmpty()) {
            throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.FILE_IO_ERROR,
                "Remote directory is not empty or contains unsynced entries: $dirRel",
            )
        }
    }

    private fun removeRemoteEmptyDirChecked(sftp: ChannelSftp, sftpDir: String, dirRel: String) {
        val attrs = sshBackend.lstatOrNull(sftp, sftpDir) ?: return
        if (!sshBackend.isListedExactly(sftp, sftpDir)) return
        if (!attrs.isDir || attrs.isLink) {
            throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.FILE_IO_ERROR,
                "Expected directory but found non-directory on remote PC: $dirRel",
            )
        }
        ensureRemoteDirEmpty(sftp, sftpDir, dirRel)
        try {
            sftp.rmdir(SshRemotePaths.sftpLiteral(sftpDir))
        } catch (e: SftpException) {
            if (e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) throw e
        }
    }

    private fun atomicSwapDirWithStagedFile(
        sftp: ChannelSftp,
        sftpTarget: String,
        rel: String,
        staged: SshWorkspaceBackend.StagedRemoteUpload,
    ): WorkspaceFileEntry {
        val backupDir = sshBackend.siblingTemp(sftpTarget)
        var dirRenamed = false
        try {
            sftp.rename(SshRemotePaths.sftpLiteral(sftpTarget), SshRemotePaths.sftpLiteral(backupDir))
            dirRenamed = true
            sftp.rename(SshRemotePaths.sftpLiteral(staged.tmpPath), SshRemotePaths.sftpLiteral(sftpTarget))
            runCatching { sftp.rmdir(SshRemotePaths.sftpLiteral(backupDir)) }
            val finalAttrs = sshBackend.statOrNull(sftp, sftpTarget) ?: staged.writtenAttrs
            return WorkspaceFileEntry(
                path = rel,
                name = rel.substringAfterLast('/'),
                isDirectory = false,
                sizeBytes = finalAttrs.size,
                updatedAt = finalAttrs.mTime * 1000L,
            )
        } catch (t: Throwable) {
            if (dirRenamed) {
                runCatching { sftp.rename(SshRemotePaths.sftpLiteral(backupDir), SshRemotePaths.sftpLiteral(sftpTarget)) }
            }
            runCatching { sftp.rm(SshRemotePaths.sftpLiteral(staged.tmpPath)) }
            throw t
        }
    }

    private fun listLocalMirrorPaths(filesDir: File): Map<String, Boolean> {
        if (!filesDir.isDirectory) return emptyMap()
        val entries = LinkedHashMap<String, Boolean>()
        filesDir.walkTopDown()
            .onEnter { dir ->
                if (dir == filesDir) return@onEnter true
                if (dir.name.startsWith(".l2s.") || dir.name.startsWith(".rikkihub-tmp-") || dir.name == ".git" || dir.name == "node_modules") {
                    return@onEnter false
                }
                if (Files.isSymbolicLink(dir.toPath())) return@onEnter false
                entries[dir.relativeTo(filesDir).invariantSeparatorsPath] = true
                true
            }
            .forEach { file ->
                if (file == filesDir) return@forEach
                val path = file.toPath()
                if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return@forEach
                if (file.name.startsWith(".l2s.") || file.name.startsWith(".rikkihub-tmp-")) return@forEach
                entries[file.relativeTo(filesDir).invariantSeparatorsPath] = false
            }
        return entries
    }

    private fun removeLocalEntryNoFollow(localFile: File, checkpointFiles: Boolean): Boolean {
        val path = localFile.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return false
        if (Files.isSymbolicLink(path)) {
            return Files.deleteIfExists(path)
        }
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            return removeLocalSubtreeNoFollow(localFile, checkpointFiles)
        }
        if (checkpointFiles && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            beforeReplace(localFile)
        }
        if (!Files.deleteIfExists(path) && Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Failed to remove local mirror file: ${localFile.name}")
        }
        return true
    }

    private fun removeLocalSubtreeNoFollow(dir: File, checkpointFiles: Boolean): Boolean {
        var removedAny = false
        val children = dir.listFiles().orEmpty()
        for (child in children) {
            if (removeLocalEntryNoFollow(child, checkpointFiles)) {
                removedAny = true
            }
        }
        val path = dir.toPath()
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.deleteIfExists(path) && Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("Failed to remove local mirror directory: ${dir.name}")
            }
            removedAny = true
        }
        return removedAny
    }

    private fun fileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(8192)
        Files.newInputStream(file.toPath()).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun sampleFileIdentity(file: File): LocalFileIdentity? = runCatching {
        val path = file.toPath()
        val attrs = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val fileKey = attrs.fileKey() ?: return null
        val ctime = Files.getAttribute(path, "unix:ctime", LinkOption.NOFOLLOW_LINKS) as? java.nio.file.attribute.FileTime
            ?: return null
        LocalFileIdentity(
            fileKey = fileKey,
            size = attrs.size(),
            mtimeMs = attrs.lastModifiedTime().toMillis(),
            ctimeMs = ctime.toMillis(),
        )
    }.getOrNull()

    private fun hashLocalFile(root: String, rel: String, file: File): String {
        val key = stableKey(root, rel)
        val before = sampleFileIdentity(file)
        val nowWallMs = System.currentTimeMillis()
        if (before != null) {
            val cached = localHashCache[key]
            // Require kernel-maintained unix:ctime & fileKey (dev,ino) match plus stable age >2.5s
            // so even mtime-preserving copy/extract (setLastModified) invalidates cache via ctime/ino.
            if (cached != null &&
                cached.identity == before &&
                nowWallMs - before.ctimeMs > RACY_STABLE_MS &&
                cached.observedWallMs - before.ctimeMs > RACY_STABLE_MS
            ) {
                return cached.sha256
            }
        }
        val sha = fileSha256(file)
        val after = sampleFileIdentity(file)
        if (before != null && after == before) {
            localHashCache[key] = CachedLocalHash(before, sha, System.currentTimeMillis())
        } else {
            localHashCache.remove(key)
        }
        return sha
    }

    private fun ensureTextWithinSyncLimit(text: String, path: String) {
        val byteLen = text.toByteArray(Charsets.UTF_8).size.toLong()
        if (byteLen > MAX_SYNC_FILE_BYTES) {
            throw WorkspaceFileOperationException(
                WorkspaceFileOperationException.CONTENT_TOO_LARGE,
                "File exceeds ${MAX_SYNC_FILE_BYTES / (1024 * 1024)} MB remote book sync limit: $path",
            )
        }
    }

    private class BoundedSyncInputStream(
        private val delegate: InputStream,
        private val maxBytes: Long,
        private val label: String,
    ) : InputStream() {
        private var count = 0L

        override fun read(): Int {
            val b = delegate.read()
            if (b >= 0) {
                count++
                if (count > maxBytes) throw tooLarge()
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) {
                count += n
                if (count > maxBytes) throw tooLarge()
            }
            return n
        }

        override fun close() = delegate.close()

        private fun tooLarge() = WorkspaceFileOperationException(
            WorkspaceFileOperationException.CONTENT_TOO_LARGE,
            "File exceeds ${maxBytes / (1024 * 1024)} MB remote book sync limit: $label",
        )
    }

    private data class RemoteVisitedEntry(val isDirectory: Boolean, val attrs: SftpATTRS)

    private fun beforeReplace(file: File) {
        runCatching { beforePullReplaces?.invoke(file) }
    }

    private fun downloadRemoteToTempFile(
        sftp: ChannelSftp,
        sftpFile: String,
        expectedSize: Long,
        tempDir: File?,
    ): Pair<File, String> {
        val dir = tempDir?.apply { mkdirs() } ?: error("Missing temp directory for remote download")
        val tmp = File.createTempFile(".sync-", ".tmp", dir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var count = 0L
            var localWriteError: Throwable? = null
            java.io.BufferedOutputStream(tmp.outputStream(), 16 * 1024).use { buffered ->
                val boundedOutput = object : OutputStream() {
                    override fun write(b: Int) {
                        write(byteArrayOf(b.toByte()), 0, 1)
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if (len <= 0) return
                        count += len
                        if (count > MAX_SYNC_FILE_BYTES) {
                            val err = WorkspaceFileOperationException(
                                WorkspaceFileOperationException.CONTENT_TOO_LARGE,
                                "File exceeds remote sync limit: $sftpFile",
                            )
                            localWriteError = err
                            throw err
                        }
                        digest.update(b, off, len)
                        try {
                            buffered.write(b, off, len)
                        } catch (io: IOException) {
                            localWriteError = io
                            throw io
                        }
                    }

                    override fun flush() {
                        try {
                            buffered.flush()
                        } catch (io: IOException) {
                            localWriteError = io
                            throw io
                        }
                    }
                }
                try {
                    // Use get(src, OutputStream) so server SFTP errors (e.g. SSH_FX_PERMISSION_DENIED)
                    // escape as genuine SftpException(id) rather than JSch InputStream's generic IOException.
                    sftp.get(SshRemotePaths.sftpLiteral(sftpFile), boundedOutput)
                } catch (t: Throwable) {
                    localWriteError?.let { throw it }
                    throw t
                }
            }
            if (expectedSize >= 0L && count != expectedSize) {
                throw IOException("Incomplete remote download ($count/$expectedSize bytes): $sftpFile")
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            return tmp to sha
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    private fun moveTempFileIntoMirror(tmp: File, target: File) {
        target.parentFile?.mkdirs()
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun snapshotLocalTree(root: String, filesDir: File): LocalTreeSnapshot {
        if (!filesDir.isDirectory) return LocalTreeSnapshot(emptySet(), emptyMap())
        val dirs = LinkedHashSet<String>()
        val files = LinkedHashMap<String, LocalFileFingerprint>()
        val liveKeys = HashSet<String>()
        filesDir.walkTopDown()
            .onEnter { dir ->
                if (dir == filesDir) return@onEnter true
                if (dir.name.startsWith(".l2s.") || dir.name.startsWith(".rikkihub-tmp-") || dir.name == ".git" || dir.name == "node_modules") {
                    return@onEnter false
                }
                if (Files.isSymbolicLink(dir.toPath())) return@onEnter false
                dirs += dir.relativeTo(filesDir).invariantSeparatorsPath
                true
            }
            .forEach { file ->
                if (file == filesDir || !file.isFile) return@forEach
                if (file.name.startsWith(".l2s.") || file.name.startsWith(".rikkihub-tmp-")) return@forEach
                if (Files.isSymbolicLink(file.toPath())) return@forEach
                val rel = file.relativeTo(filesDir).invariantSeparatorsPath
                liveKeys += stableKey(root, rel)
                val sha = hashLocalFile(root, rel, file)
                files[rel] = LocalFileFingerprint(
                    size = file.length(),
                    mtimeMs = file.lastModified(),
                    sha256 = sha,
                )
            }
        val prefix = "$root\u0000"
        localHashCache.keys.removeIf { it.startsWith(prefix) && it !in liveKeys }
        return LocalTreeSnapshot(dirs, files)
    }

    private fun stateFile(root: String): File =
        File(localBackend.filesDir(mirror(root)).parentFile, STATE_FILE_NAME)

    private fun loadState(root: String): RemoteSyncState {
        val file = stateFile(root)
        if (!file.isFile) return RemoteSyncState("")
        return runCatching {
            json.decodeFromString<RemoteSyncState>(file.readText())
        }.getOrElse { RemoteSyncState("") }
    }

    private fun saveState(root: String, state: RemoteSyncState) {
        val file = stateFile(root)
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "$STATE_FILE_NAME.tmp")
        tmp.writeText(json.encodeToString(state))
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    private fun mirror(root: String): String = root + MIRROR_SUFFIX

    companion object {
        private const val TAG = "SyncedBookSshBackend"
        private const val MANIFEST_REL_PATH = ".book/book.json"
        private const val STATE_FILE_NAME = ".remote_sync_state.json"
        private const val MIRROR_SUFFIX = ".remote"
        private const val MAX_SYNC_FILE_BYTES = 16L * 1024 * 1024
        private const val RACY_STABLE_MS = 2_500L
    }
}
