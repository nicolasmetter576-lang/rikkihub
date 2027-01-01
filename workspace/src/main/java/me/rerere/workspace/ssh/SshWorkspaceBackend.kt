package me.rerere.workspace.ssh

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.workspace.BoundedRootfsInputStream
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsEnvironment
import me.rerere.workspace.RootfsInstallProgress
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
import me.rerere.workspace.WorkspaceTreeImporter
import me.rerere.workspace.WorkspaceTransferItemResult
import me.rerere.workspace.WorkspaceTransferMode
import me.rerere.workspace.WorkspaceTransferProgress
import me.rerere.workspace.WorkspaceTransferResult
import me.rerere.workspace.collectTextMatches
import me.rerere.workspace.validateWorkspaceRevision
import me.rerere.workspace.workspaceCreationSegments
import me.rerere.workspace.workspaceRevision
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.ref.WeakReference
import java.nio.charset.StandardCharsets
import java.nio.file.FileSystems
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

/**
 * Pure on-demand SSH/SFTP [WorkspaceBackend] for remote PC directories (Normal / Harness modes).
 * Files stay on the remote machine; text saves use SHA-256 revision CAS + atomic temp-file rename.
 */
class SshWorkspaceBackend(
    private val pool: SshConnectionPool,
    private val localBackend: LocalWorkspaceBackend,
    private val localTempRoot: File,
    private val config: WorkspaceConfig = WorkspaceConfig(),
) : WorkspaceBackend {
    private val rootMutexes = ConcurrentHashMap<String, Mutex>()
    private val random = SecureRandom()
    private val remoteHashCapabilities = ConcurrentHashMap<String, CachedRemoteHashCapability>()
    private val remoteHashProbeLocks = ConcurrentHashMap<String, Any>()
    private val activeTempPaths = ConcurrentHashMap.newKeySet<String>()

    private fun <T> withRootLock(root: String, block: () -> T): T {
        val mutex = rootMutexes.computeIfAbsent(root) { Mutex() }
        return runBlocking { mutex.lock(); try { block() } finally { mutex.unlock() } }
    }

    private suspend fun <T> withSuspendingRootLock(root: String, block: suspend () -> T): T =
        rootMutexes.computeIfAbsent(root) { Mutex() }.withLock { block() }

    override fun ensureWorkspace(root: String) = Unit

    override fun filesDir(root: String): File = localBackend.filesDir(root)

    override fun hasRootfs(root: String): Boolean = true

    override fun rootfsEnvironment(root: String): RootfsEnvironment =
        RootfsEnvironment(shell = "ssh", distro = "Remote SSH")

    override fun workspaceExists(root: String): Boolean = true

    internal fun evictConnection(root: String) {
        remoteHashCapabilities.remove(root)
        pool.evict(root)
    }

    override fun deleteWorkspace(root: String): Boolean {
        remoteHashCapabilities.remove(root)
        pool.evict(root)
        return localBackend.deleteWorkspace(root)
    }

    override fun cleanupAllTempDirs() = localBackend.cleanupAllTempDirs()

    override fun listFiles(root: String, path: String, area: WorkspaceStorageArea): List<WorkspaceFileEntry> {
        if (area == WorkspaceStorageArea.LINUX) {
            throw UnsupportedOperationException("Remote workspace has no local Linux area")
        }
        return pool.withSftp(root) { sftp, target ->
            val rel = SshRemotePaths.normalizeRelative(path)
            val sftpDir = sftpPath(target, rel)
            val attrs = lstatOrNull(sftp, sftpDir)
                ?: throw WorkspaceFileOperationException(WorkspaceFileOperationException.FILE_NOT_FOUND, "Path does not exist: $path")
            if (!attrs.isDir && !(attrs.isLink && statOrNull(sftp, sftpDir)?.isDir == true)) {
                throw IllegalArgumentException("Path is not a directory: $path")
            }
            val entries = listRemoteDir(sftp, sftpDir, rel)
            if (entries.size > config.maxListEntries) entries.take(config.maxListEntries) else entries
        }
    }

    override fun stat(root: String, path: String, area: WorkspaceStorageArea): WorkspacePathInfo {
        if (area == WorkspaceStorageArea.LINUX) {
            return WorkspacePathInfo(path, exists = false, isDirectory = false, isFile = false, sizeBytes = 0L, updatedAt = 0L)
        }
        return pool.withSftp(root) { sftp, target ->
            val rel = SshRemotePaths.normalizeRelative(path)
            val sftpTarget = sftpPath(target, rel)
            val attrs = statOrNull(sftp, sftpTarget)
            val displayPath = if (rel.isEmpty()) "." else rel
            if (attrs == null) {
                WorkspacePathInfo(displayPath, exists = false, isDirectory = false, isFile = false, sizeBytes = 0L, updatedAt = 0L)
            } else {
                WorkspacePathInfo(
                    path = displayPath,
                    exists = true,
                    isDirectory = attrs.isDir,
                    isFile = attrs.isReg,
                    sizeBytes = if (attrs.isReg) attrs.size else 0L,
                    updatedAt = attrs.mTime * 1000L,
                )
            }
        }
    }

    // Older hand-entered paths could carry padding. Never redirect a write, or prefer the trimmed
    // sibling of an existing file returned by the browser.
    private fun existingReadPath(sftp: ChannelSftp, target: SshTarget, path: String): String {
        val exact = SshRemotePaths.normalizeRelative(path)
        if (path == path.trim() || lstatOrNull(sftp, sftpPath(target, exact)) != null) return exact
        return SshRemotePaths.normalizeRelative(path.trim())
    }

    override fun readText(root: String, path: String): String =
        pool.withSftp(root) { sftp, target ->
            val rel = existingReadPath(sftp, target, path)
            val bytes = readBoundedSftpBytes(sftp, sftpPath(target, rel), config.maxReadBytes)
            bytes.toString(StandardCharsets.UTF_8)
        }

    override fun readTextSnapshot(root: String, path: String, area: WorkspaceStorageArea): WorkspaceTextSnapshot {
        if (area == WorkspaceStorageArea.LINUX) {
            throw UnsupportedOperationException("Remote workspace has no local Linux area")
        }
        return withRootLock(root) {
            pool.withSftp(root) { sftp, target ->
                val rel = existingReadPath(sftp, target, path)
                val bytes = readBoundedSftpBytes(sftp, sftpPath(target, rel), config.maxReadBytes)
                WorkspaceTextSnapshot(WorkspaceSourceText(bytes).content, workspaceRevision(bytes))
            }
        }
    }

    override fun writeTextWithRevision(
        root: String,
        path: String,
        text: String,
        expectedRevision: String,
        guard: WorkspaceTextWriteGuard?,
    ): WorkspaceTextWriteResult {
        validateWorkspaceRevision(expectedRevision)
        return withRootLock(root) {
            pool.withSftp(root) { sftp, target ->
                val rel = SshRemotePaths.normalizeRelative(path)
                if (rel.isEmpty()) {
                    throw WorkspaceFileOperationException(WorkspaceFileOperationException.INVALID_PATH, "Invalid file path")
                }
                val sftpTarget = sftpPath(target, rel)
                val maxBytes = maxOf(config.maxReadBytes, config.maxWriteBytes)
                val oldBytes = try {
                    readBoundedSftpBytes(sftp, sftpTarget, maxBytes)
                } catch (e: WorkspaceFileOperationException) {
                    if (e.code == WorkspaceFileOperationException.FILE_NOT_FOUND ||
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
                    val attrs = statOrNull(sftp, sftpTarget)
                    WorkspaceTextWriteResult(
                        entry = WorkspaceFileEntry(
                            path = rel,
                            name = rel.substringAfterLast('/'),
                            isDirectory = false,
                            sizeBytes = attrs?.size ?: oldBytes.size.toLong(),
                            updatedAt = (attrs?.mTime ?: 0) * 1000L,
                        ),
                        revision = expectedRevision,
                    )
                } else {
                    val encoded = original.encode(text, config.maxWriteBytes)
                    val newRevision = workspaceRevision(encoded)
                    guard?.validate()
                    guard?.beforeWrite(null, oldBytes, encoded)
                    val entry = atomicPutFile(sftp, sftpTarget, rel, encoded) {
                        if (guard != null) {
                            if (workspaceRevision(readBoundedSftpBytes(sftp, sftpTarget, maxBytes)) != expectedRevision) {
                                throw WorkspaceFileRevisionConflictException()
                            }
                            guard.validate()
                        }
                    }
                    guard?.written()
                    WorkspaceTextWriteResult(entry, newRevision)
                }
            }
        }
    }

    override fun mkdir(root: String, path: String, area: WorkspaceStorageArea): WorkspaceFileEntry {
        if (area == WorkspaceStorageArea.LINUX) {
            throw UnsupportedOperationException("Remote workspace has no local Linux area")
        }
        return withRootLock(root) {
            pool.withSftp(root) { sftp, target ->
                val rel = SshRemotePaths.normalizeRelative(path)
                require(rel.isNotEmpty()) { "Refusing to recreate workspace root" }
                val sftpTarget = sftpPath(target, rel)
                ensureDirs(sftp, sftpTarget)
                val attrs = statOrNull(sftp, sftpTarget)
                WorkspaceFileEntry(
                    path = rel,
                    name = rel.substringAfterLast('/'),
                    isDirectory = true,
                    sizeBytes = 0L,
                    updatedAt = (attrs?.mTime ?: 0) * 1000L,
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
            pool.withSftp(root) { sftp, target ->
                val rel = segments.joinToString("/")
                val parentRel = segments.dropLast(1).joinToString("/")
                val parentSftp = sftpPath(target, parentRel)
                val parentAttrs = lstatOrNull(sftp, parentSftp)
                    ?: throw WorkspaceFileOperationException(WorkspaceFileOperationException.PARENT_NOT_FOUND, "Parent directory does not exist")
                if (parentAttrs.isLink) {
                    throw WorkspaceFileOperationException(WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED, "Parent contains symbolic link")
                }
                if (!parentAttrs.isDir) {
                    throw WorkspaceFileOperationException(WorkspaceFileOperationException.PARENT_NOT_DIRECTORY, "Parent is not a directory")
                }
                val sftpTarget = sftpPath(target, rel)
                if (lstatOrNull(sftp, sftpTarget) != null) {
                    throw WorkspaceFileAlreadyExistsException()
                }
                atomicPutFile(sftp, sftpTarget, rel, bytes)
            }
        }

    override fun createDirectory(root: String, path: String): WorkspaceFileEntry =
        withRootLock(root) {
            val segments = workspaceCreationSegments(path)
            pool.withSftp(root) { sftp, target ->
                val rel = segments.joinToString("/")
                val parentRel = segments.dropLast(1).joinToString("/")
                val parentSftp = sftpPath(target, parentRel)
                val parentAttrs = lstatOrNull(sftp, parentSftp)
                    ?: throw WorkspaceFileOperationException(WorkspaceFileOperationException.PARENT_NOT_FOUND, "Parent directory does not exist")
                if (parentAttrs.isLink) {
                    throw WorkspaceFileOperationException(WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED, "Parent contains symbolic link")
                }
                if (!parentAttrs.isDir) {
                    throw WorkspaceFileOperationException(WorkspaceFileOperationException.PARENT_NOT_DIRECTORY, "Parent is not a directory")
                }
                val sftpTarget = sftpPath(target, rel)
                if (lstatOrNull(sftp, sftpTarget) != null) {
                    throw WorkspaceFileAlreadyExistsException()
                }
                sftp.mkdir(sftpTarget)
                val attrs = statOrNull(sftp, sftpTarget)
                WorkspaceFileEntry(
                    path = rel,
                    name = segments.last(),
                    isDirectory = true,
                    sizeBytes = 0L,
                    updatedAt = (attrs?.mTime ?: 0) * 1000L,
                )
            }
        }

    override fun writeText(root: String, path: String, text: String, overwrite: Boolean): WorkspaceFileEntry {
        if (!overwrite) return createFile(root, path, text)
        return withRootLock(root) {
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            require(bytes.size <= config.maxWriteBytes) {
                "Content is too large to write: ${bytes.size} bytes"
            }
            pool.withSftp(root) { sftp, target ->
                val rel = SshRemotePaths.normalizeRelative(path)
                require(rel.isNotEmpty()) { "Refusing to write workspace root" }
                val sftpTarget = sftpPath(target, rel)
                val existing = statOrNull(sftp, sftpTarget)
                require(existing == null || existing.isReg) { "Path is not a file: $path" }
                val parentRel = rel.substringBeforeLast('/', "")
                if (parentRel.isNotEmpty()) {
                    ensureDirs(sftp, sftpPath(target, parentRel))
                }
                atomicPutFile(sftp, sftpTarget, rel, bytes)
            }
        }
    }

    // Continuous links can outlive a directory. Recheck every component on each connection.
    private fun transferPath(sftp: ChannelSftp, target: SshTarget, path: String, createParents: Boolean = false): String {
        require(SshRemotePaths.normalizeRelative(path) == path)
        val base = sftpPath(target, "")
        val anchor = sftp.realpath(base)
        var current = ""
        for (component in path.split('/').filter { it.isNotEmpty() }) {
            current = if (current.isEmpty()) component else "$current/$component"
            val remote = sftpPath(target, current)
            val attrs = lstatOrNull(sftp, remote)
            if (attrs == null) {
                if (createParents && current != path) sftp.mkdir(remote) else break
            } else {
                require(!attrs.isLink && if (current == path) attrs.isDir || attrs.isReg else attrs.isDir)
            }
            require(isWithinCanonicalDir(sftp.realpath(remote), anchor))
        }
        return sftpPath(target, path)
    }

    fun listLinkedFolder(root: String, path: String) = pool.withSftp(root) { sftp, target ->
        listRemoteDir(sftp, transferPath(sftp, target, path), path, skipSymlinks = true)
    }

    fun linkedEntry(root: String, path: String): WorkspaceFileEntry? = pool.withSftp(root) { sftp, target ->
        val item = lstatOrNull(sftp, transferPath(sftp, target, path)) ?: return@withSftp null
        WorkspaceFileEntry(path, path.substringAfterLast('/'), item.isDir, item.size, item.mTime * 1000L)
    }

    fun readLinkedFile(root: String, path: String, out: OutputStream) = pool.withSftp(root) { sftp, target ->
        val file = transferPath(sftp, target, path)
        require(lstatOrNull(sftp, file)?.isReg == true)
        sftp.get(SshRemotePaths.sftpLiteral(file), out)
    }

    private fun linkedRevision(root: String, sftp: ChannelSftp, target: SshTarget, remote: String): String? {
        val attrs = lstatOrNull(sftp, remote) ?: return null
        require(attrs.isReg && !attrs.isLink)
        // Always compute fresh per checkpoint (never cached across checkpoints); fall back seamlessly to SFTP.
        remoteSha256RegularFileOrNull(root, sftp, target, remote, attrs)?.let { return it }
        return streamSftpSha256(sftp, remote)
    }

    private fun streamSftpSha256(sftp: ChannelSftp, remote: String): String {
        val hash = java.security.MessageDigest.getInstance("SHA-256")
        sftp.get(SshRemotePaths.sftpLiteral(remote)).use { input ->
            val bytes = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(bytes)
                if (count < 0) break
                hash.update(bytes, 0, count)
            }
        }
        return hash.digest().toHexString()
    }

    fun publishFile(
        root: String, path: String, input: InputStream, expectedHash: String?, hash: String,
        size: Long, resumeId: String?,
    ) = withRootLock(root) {
        pool.withSftp(root) { sftp, target ->
            val dest = transferPath(sftp, target, path, createParents = expectedHash == null)
            if (linkedRevision(root, sftp, target, dest) != expectedHash) throw WorkspaceFileRevisionConflictException()
            val resumable = size >= 1024 * 1024 && resumeId != null
            val temp = if (resumable) {
                val token = workspaceRevision("$resumeId/$hash/$path".toByteArray())
                dest.substringBeforeLast('/', "") + "/" + TMP_PREFIX + token
            } else siblingTemp(dest)
            withActiveTempPath(temp) {
                val partial = lstatOrNull(sftp, temp)
                if (partial != null) {
                    // Neither the remote length nor a previous job's progress proves a resumable prefix.
                    require(resumable && partial.isReg && !partial.isLink && partial.size in 0..size)
                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(64 * 1024)
                    var left = partial.size
                    while (left > 0) {
                        val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                        require(n > 0)
                        digest.update(buffer, 0, n)
                        left -= n
                    }
                    check(linkedRevision(root, sftp, target, temp) == digest.digest().toHexString())
                }
                var retain = false
                try {
                    val mode = if (partial != null) ChannelSftp.APPEND else ChannelSftp.OVERWRITE
                    sftp.put(SshRemotePaths.sftpLiteral(temp), mode).use { input.copyTo(it) }
                    check(linkedRevision(root, sftp, target, temp) == hash)
                    val original = lstatOrNull(sftp, dest)
                    if (original != null && expectedHash != null) {
                        sftp.chmod(original.permissions and 0x1ff, SshRemotePaths.sftpLiteral(temp))
                    }
                    if (linkedRevision(root, sftp, target, transferPath(sftp, target, path)) != expectedHash) {
                        throw WorkspaceFileRevisionConflictException()
                    }
                    if (expectedHash == null) {
                        sftp.rename(SshRemotePaths.sftpLiteral(temp), SshRemotePaths.sftpLiteral(dest))
                    } else replaceFromTemp(sftp, temp, dest)
                    check(linkedRevision(root, sftp, target, dest) == hash)
                } catch (failure: Throwable) {
                    retain = resumable && (failure is IOException || failure is SftpException)
                    throw failure
                } finally {
                    if (!retain) runCatching { sftp.rm(SshRemotePaths.sftpLiteral(temp)) }
                }
            }
        }
    }

    fun deleteMatchingFile(root: String, path: String, expectedHash: String) = withRootLock(root) {
        pool.withSftp(root) { sftp, target ->
            val file = transferPath(sftp, target, path)
            if (linkedRevision(root, sftp, target, file) != expectedHash) throw WorkspaceFileRevisionConflictException()
            sftp.rm(SshRemotePaths.sftpLiteral(file))
        }
    }

    override fun importFile(
        root: String,
        destinationPath: String,
        area: WorkspaceStorageArea,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry {
        if (area == WorkspaceStorageArea.LINUX) {
            throw UnsupportedOperationException("Remote workspace has no local Linux area")
        }
        return withRootLock(root) {
            pool.withSftp(root) { sftp, target ->
                val destRel = SshRemotePaths.normalizeRelative(destinationPath)
                if (destRel.isNotEmpty()) ensureDirs(sftp, sftpPath(target, destRel))
                val baseName = fileName.trim().ifEmpty { "file" }
                val rel = findAvailableName(sftp, target, destRel, baseName, isDirectory = false)
                val sftpTarget = sftpPath(target, rel)
                streamUploadToTarget(sftp, sftpTarget, rel, inputStream)
            }
        }
    }

    override suspend fun importFolder(
        root: String,
        destinationPath: String,
        area: WorkspaceStorageArea,
        treeRoot: WorkspaceImportNode,
    ): WorkspaceImportResult = withContext(Dispatchers.IO) {
        if (area == WorkspaceStorageArea.LINUX) {
            throw UnsupportedOperationException("Remote workspace has no local Linux area")
        }
        withSuspendingRootLock(root) {
            val stageDir = Files.createTempDirectory(localTempRoot.apply { mkdirs() }.toPath(), "ssh-import-").toFile()
            try {
                val res = WorkspaceTreeImporter(WorkspaceFileSystem()).import(stageDir, "", treeRoot)
                val stagedFolder = File(stageDir, res.rootName)
                pool.withSftp(root) { sftp, target ->
                    val destRel = SshRemotePaths.normalizeRelative(destinationPath)
                    if (destRel.isNotEmpty()) ensureDirs(sftp, sftpPath(target, destRel))
                    val folderRel = findAvailableName(sftp, target, destRel, res.rootName, isDirectory = true)
                    val folderSftp = sftpPath(target, folderRel)
                    sftp.mkdir(folderSftp)
                    try {
                        uploadLocalTree(sftp, stagedFolder, target, folderRel)
                    } catch (t: Throwable) {
                        runCatching { deleteTreeSftp(sftp, folderSftp) }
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
        if (area == WorkspaceStorageArea.LINUX) {
            throw UnsupportedOperationException("Remote workspace has no local Linux area")
        }
        val job = coroutineContext[Job]
        outputStream.use { raw ->
            coroutineContext.ensureActive()
            require(paths.isNotEmpty()) { "Nothing selected to archive" }
            pool.withSftp(root) { sftp, target ->
                val normalized = paths.map { rel ->
                    val clean = SshRemotePaths.normalizeRelative(rel)
                    require(clean.isNotEmpty()) { "Refusing to archive workspace root" }
                    clean
                }.distinct().sortedBy { it.length }

                // Deduplicate descendants if an ancestor directory is also selected.
                val selected = mutableListOf<String>()
                for (p in normalized) {
                    if (selected.none { p == it || p.startsWith("$it/") }) {
                        selected += p
                    }
                }
                val base = selected.map { it.substringBeforeLast('/', "") }
                    .reduce { acc, parent -> commonParent(acc, parent) }

                var files = 0
                var dirs = 0
                ZipOutputStream(BufferedOutputStream(raw)).use { zip ->
                    fun addEntry(rel: String) {
                        if (job?.isActive == false) throw CancellationException()
                        val sftpItem = sftpPath(target, rel)
                        val lstat = lstatOrNull(sftp, sftpItem)
                            ?: throw WorkspaceFileOperationException(WorkspaceFileOperationException.FILE_NOT_FOUND, "Path does not exist: $rel")
                        if (lstat.isLink) {
                            throw WorkspaceFileOperationException(WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED, "Symbolic links cannot be archived: $rel")
                        }
                        val entryRel = if (base.isEmpty()) rel else rel.removePrefix("$base/")
                        if (lstat.isDir) {
                            dirs++
                            zip.putNextEntry(ZipEntry("$entryRel/"))
                            zip.closeEntry()
                            val children = listRemoteRaw(sftp, sftpItem)
                                .filter { it.filename != "." && it.filename != ".." && !it.filename.startsWith(".rikkihub-tmp-") && !it.filename.startsWith(".l2s.") }
                                .sortedBy { it.filename }
                            for (child in children) {
                                if (!child.attrs.isLink) {
                                    addEntry("$rel/${child.filename}")
                                }
                            }
                        } else if (lstat.isReg) {
                            files++
                            zip.putNextEntry(ZipEntry(entryRel))
                            sftp.get(SshRemotePaths.sftpLiteral(sftpItem)).use { input -> input.copyTo(zip, 16 * 1024) }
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
        if (area == WorkspaceStorageArea.LINUX) {
            throw UnsupportedOperationException("Remote workspace has no local Linux area")
        }
        withSuspendingRootLock(root) {
            val rel = SshRemotePaths.normalizeRelative(path)
            require(rel.isNotEmpty()) { "Archive path is required" }
            val stageDir = Files.createTempDirectory(localTempRoot.apply { mkdirs() }.toPath(), "ssh-extract-").toFile()
            try {
                val archiveName = rel.substringAfterLast('/')
                val stageFiles = File(stageDir, "files").apply { mkdirs() }
                val stageTmp = File(stageDir, "tmp").apply { mkdirs() }
                val localArchive = File(stageFiles, archiveName)
                pool.withSftp(root) { sftp, target ->
                    val sftpArchive = sftpPath(target, rel)
                    val attrs = statOrNull(sftp, sftpArchive)
                        ?: throw WorkspaceFileOperationException(WorkspaceFileOperationException.FILE_NOT_FOUND, "Archive not found: $path")
                    require(attrs.isReg) { "Not a file: $path" }
                    localArchive.outputStream().use { out -> sftp.get(SshRemotePaths.sftpLiteral(sftpArchive), out) }
                }
                val extractor = WorkspaceArchiveExtractor()
                val result = extractor.extract(stageFiles, stageTmp, archiveName, password, nameEncoding, onProgress)
                localArchive.delete()

                val targetParentRel = rel.substringBeforeLast('/', "")
                pool.withSftp(root) { sftp, target ->
                    val extractedRoot = File(stageFiles, result.path)
                    val remoteDestRel = findAvailableName(sftp, target, targetParentRel, result.name, isDirectory = result.isDirectory)
                    if (result.isDirectory) {
                        val remoteDirSftp = sftpPath(target, remoteDestRel)
                        ensureDirs(sftp, remoteDirSftp)
                        uploadLocalTree(sftp, extractedRoot, target, remoteDestRel)
                    } else {
                        extractedRoot.inputStream().use { input ->
                            streamUploadToTarget(sftp, sftpPath(target, remoteDestRel), remoteDestRel, input)
                        }
                    }
                    result.copy(path = remoteDestRel, name = remoteDestRel.substringAfterLast('/'))
                }
            } finally {
                stageDir.deleteRecursively()
            }
        }
    }

    override fun fileSize(root: String, path: String, area: WorkspaceStorageArea): Long {
        if (area == WorkspaceStorageArea.LINUX) throw UnsupportedOperationException("Remote workspace has no local Linux area")
        return pool.withSftp(root) { sftp, target ->
            val rel = SshRemotePaths.normalizeRelative(path)
            val attrs = statOrNull(sftp, sftpPath(target, rel))
                ?: throw WorkspaceFileOperationException(WorkspaceFileOperationException.FILE_NOT_FOUND, "File does not exist: $path")
            require(attrs.isReg) { "Path is not a file: $path" }
            attrs.size
        }
    }

    override fun exportFile(root: String, path: String, area: WorkspaceStorageArea, outputStream: OutputStream) {
        if (area == WorkspaceStorageArea.LINUX) throw UnsupportedOperationException("Remote workspace has no local Linux area")
        outputStream.use { out ->
            pool.withSftp(root) { sftp, target ->
                val rel = SshRemotePaths.normalizeRelative(path)
                val sftpFile = sftpPath(target, rel)
                val attrs = statOrNull(sftp, sftpFile)
                    ?: throw WorkspaceFileOperationException(WorkspaceFileOperationException.FILE_NOT_FOUND, "File does not exist: $path")
                require(attrs.isReg) { "Path is not a file: $path" }
                sftp.get(SshRemotePaths.sftpLiteral(sftpFile), out)
            }
        }
    }

    // ---- rootfs* (Agent tools) ------------------------------------------------------------------

    internal enum class ScopedSftpCheckMode {
        STAT,
        READ_OR_LIST,
        WRITE_OR_CREATE,
    }

    private fun remoteLocalMountSelection(mounts: WorkspaceMountSelection): WorkspaceMountSelection {
        val allowed = if (mounts.filesScope != null) setOf("/tool_outputs") else setOf("/tool_outputs", "/subagent_runs")
        return WorkspaceMountSelection(
            exposedTargets = mounts.exposedTargets intersect allowed,
            filesScope = mounts.filesScope,
        )
    }

    private fun requireRemoteRel(target: SshTarget, cleanGuest: String, originalPath: String, filesScope: String?): String =
        SshRemotePaths.resolveRemoteRelativeFromNormalizedGuest(target.config.remotePath, cleanGuest, filesScope)
            ?: throw IllegalArgumentException(
                if (filesScope != null) WorkspaceFilesScope.outsideMessage(filesScope)
                else "Path is outside the connected remote directory: $originalPath",
            )

    override fun rootfsFileSize(root: String, path: String, mounts: WorkspaceMountSelection): Long {
        return when (val route = SshRemotePaths.classifyLocalMountBeforeSsh(path, mounts, localBackend::hasBoundAgentMount, exactName = true)) {
            is SshRemotePaths.LocalMountClassification.Rejected -> throw IllegalArgumentException(route.message)
            is SshRemotePaths.LocalMountClassification.PhoneLocalReadOnly ->
                localBackend.rootfsFileSize(root, route.cleanGuest, remoteLocalMountSelection(mounts))
            is SshRemotePaths.LocalMountClassification.ProceedRemote -> pool.withSftp(root) { sftp, t ->
                val rel = requireRemoteRel(t, route.cleanGuest, path, mounts.filesScope)
                mounts.filesScope?.let { scope ->
                    verifyScopedSftpPath(sftp, t, scope, rel, ScopedSftpCheckMode.READ_OR_LIST)
                }
                val sftpFile = sftpPath(t, rel)
                val attrs = (if (mounts.filesScope != null) lstatOrNull(sftp, sftpFile) else statOrNull(sftp, sftpFile))
                    ?: throw IllegalArgumentException("File does not exist: $path")
                require(attrs.isReg) { "Path is not a file: $path" }
                attrs.size
            }
        }
    }

    override fun exportRootfsFile(root: String, path: String, outputStream: OutputStream, mounts: WorkspaceMountSelection) {
        when (val route = SshRemotePaths.classifyLocalMountBeforeSsh(path, mounts, localBackend::hasBoundAgentMount, exactName = true)) {
            is SshRemotePaths.LocalMountClassification.Rejected -> throw IllegalArgumentException(route.message)
            is SshRemotePaths.LocalMountClassification.PhoneLocalReadOnly ->
                localBackend.exportRootfsFile(root, route.cleanGuest, outputStream, remoteLocalMountSelection(mounts))
            is SshRemotePaths.LocalMountClassification.ProceedRemote -> outputStream.use { out ->
                pool.withSftp(root) { sftp, t ->
                    val rel = requireRemoteRel(t, route.cleanGuest, path, mounts.filesScope)
                    mounts.filesScope?.let { scope ->
                        verifyScopedSftpPath(sftp, t, scope, rel, ScopedSftpCheckMode.READ_OR_LIST)
                    }
                    val sftpFile = sftpPath(t, rel)
                    val attrs = (if (mounts.filesScope != null) lstatOrNull(sftp, sftpFile) else statOrNull(sftp, sftpFile))
                        ?: throw IllegalArgumentException("File does not exist: $path")
                    require(attrs.isReg) { "Path is not a file: $path" }
                    sftp.get(SshRemotePaths.sftpLiteral(sftpFile), out)
                }
            }
        }
    }

    override fun <T> readRootfsFileBounded(
        root: String, path: String, maxBytes: Long, mounts: WorkspaceMountSelection, read: (InputStream) -> T,
    ): T {
        return when (val route = SshRemotePaths.classifyLocalMountBeforeSsh(path, mounts, localBackend::hasBoundAgentMount, exactName = true)) {
            is SshRemotePaths.LocalMountClassification.Rejected -> throw IllegalArgumentException(route.message)
            is SshRemotePaths.LocalMountClassification.PhoneLocalReadOnly ->
                localBackend.readRootfsFileBounded(root, route.cleanGuest, maxBytes, remoteLocalMountSelection(mounts), read)
            is SshRemotePaths.LocalMountClassification.ProceedRemote -> {
                pool.withSftp(root) { sftp, t ->
                    val rel = requireRemoteRel(t, route.cleanGuest, path, mounts.filesScope)
                    mounts.filesScope?.let { scope ->
                        verifyScopedSftpPath(sftp, t, scope, rel, ScopedSftpCheckMode.READ_OR_LIST)
                    }
                    val sftpFile = sftpPath(t, rel)
                    val attrs = (if (mounts.filesScope != null) lstatOrNull(sftp, sftpFile) else statOrNull(sftp, sftpFile))
                        ?: throw IllegalArgumentException("File does not exist: $path")
                    require(attrs.isReg) { "Path is not a file: $path" }
                    if (attrs.size > maxBytes) throw WorkspaceFileReadLimitExceededException(maxBytes + 1)
                    BoundedRootfsInputStream(sftp.get(SshRemotePaths.sftpLiteral(sftpFile)), maxBytes).use(read)
                }
            }
        }
    }

    override fun rootfsFileSha256OrNull(root: String, path: String, mounts: WorkspaceMountSelection): String? {
        return when (val route = SshRemotePaths.classifyLocalMountBeforeSsh(path, mounts, localBackend::hasBoundAgentMount, exactName = true)) {
            is SshRemotePaths.LocalMountClassification.Rejected,
            is SshRemotePaths.LocalMountClassification.PhoneLocalReadOnly,
            -> null
            is SshRemotePaths.LocalMountClassification.ProceedRemote -> runCatching {
                pool.withSftp(root) { sftp, t ->
                    val rel = requireRemoteRel(t, route.cleanGuest, path, mounts.filesScope)
                    mounts.filesScope?.let { scope ->
                        verifyScopedSftpPath(sftp, t, scope, rel, ScopedSftpCheckMode.READ_OR_LIST)
                    }
                    val sftpFile = sftpPath(t, rel)
                    val attrs = lstatOrNull(sftp, sftpFile) ?: return@withSftp null
                    if (!attrs.isReg || attrs.isLink) return@withSftp null
                    remoteSha256RegularFileOrNull(root, sftp, t, sftpFile, attrs)
                }
            }.getOrNull()
        }
    }

    override fun rootfsStat(root: String, path: String, mounts: WorkspaceMountSelection): WorkspacePathInfo {
        return when (val route = SshRemotePaths.classifyLocalMountBeforeSsh(path, mounts, localBackend::hasBoundAgentMount, exactName = true)) {
            is SshRemotePaths.LocalMountClassification.Rejected -> throw IllegalArgumentException(route.message)
            is SshRemotePaths.LocalMountClassification.PhoneLocalReadOnly ->
                localBackend.rootfsStat(root, route.cleanGuest, remoteLocalMountSelection(mounts))
            is SshRemotePaths.LocalMountClassification.ProceedRemote -> pool.withSftp(root) { sftp, t ->
                val rel = requireRemoteRel(t, route.cleanGuest, path, mounts.filesScope)
                mounts.filesScope?.let { scope ->
                    verifyScopedSftpPath(sftp, t, scope, rel, ScopedSftpCheckMode.STAT)
                }
                val sftpTarget = sftpPath(t, rel)
                val attrs = if (mounts.filesScope != null) lstatOrNull(sftp, sftpTarget) else statOrNull(sftp, sftpTarget)
                if (attrs == null) {
                    WorkspacePathInfo(path, exists = false, isDirectory = false, isFile = false, sizeBytes = 0L, updatedAt = 0L)
                } else {
                    WorkspacePathInfo(
                        path = path,
                        exists = true,
                        isDirectory = attrs.isDir,
                        isFile = attrs.isReg,
                        sizeBytes = if (attrs.isReg) attrs.size else 0L,
                        updatedAt = attrs.mTime * 1000L,
                    )
                }
            }
        }
    }

    override fun listRootfs(root: String, path: String, mounts: WorkspaceMountSelection): List<WorkspaceFileEntry> {
        return when (val route = SshRemotePaths.classifyLocalMountBeforeSsh(path, mounts, localBackend::hasBoundAgentMount, exactName = true)) {
            is SshRemotePaths.LocalMountClassification.Rejected -> throw IllegalArgumentException(route.message)
            is SshRemotePaths.LocalMountClassification.PhoneLocalReadOnly ->
                localBackend.listRootfs(root, route.cleanGuest, remoteLocalMountSelection(mounts))
            is SshRemotePaths.LocalMountClassification.ProceedRemote -> pool.withSftp(root) { sftp, t ->
                val rel = requireRemoteRel(t, route.cleanGuest, path, mounts.filesScope)
                val scoped = mounts.filesScope != null
                mounts.filesScope?.let { scope ->
                    verifyScopedSftpPath(sftp, t, scope, rel, ScopedSftpCheckMode.READ_OR_LIST)
                }
                val sftpDir = sftpPath(t, rel)
                val attrs = (if (scoped) lstatOrNull(sftp, sftpDir) else statOrNull(sftp, sftpDir))
                    ?: throw IllegalArgumentException("Directory does not exist: $path")
                require(attrs.isDir) { "Path is not a directory: $path" }
                val prefix = path.replace('\\', '/').trimEnd('/').ifBlank { "" }
                listRemoteDir(sftp, sftpDir, relPrefix = "", skipSymlinks = scoped).map { entry ->
                    val abs = if (prefix.isEmpty() || prefix == "/") "/${entry.name}" else "$prefix/${entry.name}"
                    entry.copy(path = abs)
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
        val route = SshRemotePaths.classifyLocalMountBeforeSsh(path, mounts, localBackend::hasBoundAgentMount, exactName = true)
        val cleanGuest = when (route) {
            is SshRemotePaths.LocalMountClassification.Rejected -> throw IllegalArgumentException(route.message)
            is SshRemotePaths.LocalMountClassification.PhoneLocalReadOnly ->
                throw IllegalArgumentException("Phone-local mount is read-only on remote workspaces: $path")
            is SshRemotePaths.LocalMountClassification.ProceedRemote -> route.cleanGuest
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
            val entry = pool.withSftp(root) { sftp, t ->
                val rel = requireRemoteRel(t, cleanGuest, path, mounts.filesScope)
                require(rel.isNotEmpty()) { "Refusing to write workspace root: $path" }
                val canonicalScope = mounts.filesScope?.let { scope ->
                    verifyScopedSftpPath(sftp, t, scope, rel, ScopedSftpCheckMode.WRITE_OR_CREATE)
                }
                val sftpTarget = sftpPath(t, rel)
                if (!overwrite) {
                    val segments = workspaceCreationSegments(rel)
                    val parentRel = segments.dropLast(1).joinToString("/")
                    val parentSftp = sftpPath(t, parentRel)
                    val parentAttrs = lstatOrNull(sftp, parentSftp)
                        ?: throw WorkspaceFileOperationException(WorkspaceFileOperationException.PARENT_NOT_FOUND, "Parent directory does not exist")
                    if (parentAttrs.isLink) {
                        throw WorkspaceFileOperationException(WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED, "Parent contains symbolic link")
                    }
                    if (!parentAttrs.isDir) {
                        throw WorkspaceFileOperationException(WorkspaceFileOperationException.PARENT_NOT_DIRECTORY, "Parent is not a directory")
                    }
                    if (lstatOrNull(sftp, sftpTarget) != null) {
                        throw WorkspaceFileAlreadyExistsException()
                    }
                    atomicPutFile(sftp, sftpTarget, rel, bytes)
                } else {
                    val existing = if (canonicalScope != null) lstatOrNull(sftp, sftpTarget) else statOrNull(sftp, sftpTarget)
                    if (canonicalScope != null && existing?.isLink == true) {
                        throw WorkspaceFileOperationException(WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED, "Symbolic link is not allowed: $path")
                    }
                    require(existing == null || existing.isReg) { "Path is not a file: $path" }
                    val parentRel = rel.substringBeforeLast('/', "")
                    if (parentRel.isNotEmpty()) {
                        if (canonicalScope != null) {
                            ensureDirsNoSymlinks(sftp, t, parentRel, mounts.filesScope, canonicalScope)
                        } else {
                            ensureDirs(sftp, sftpPath(t, parentRel))
                        }
                    }
                    atomicPutFile(sftp, sftpTarget, rel, bytes)
                }
            }
            val normalizedDisplay = path.replace('\\', '/').trimEnd('/')
            entry.copy(path = path, name = normalizedDisplay.substringAfterLast('/').ifBlank { "/" })
        }
    }

    // ---- File mutations / search -----------------------------------------------------------------

    override fun deleteFile(root: String, path: String, recursive: Boolean, area: WorkspaceStorageArea): Boolean {
        if (area == WorkspaceStorageArea.LINUX) return false
        return withRootLock(root) {
            val rel = SshRemotePaths.normalizeRelative(path)
            require(rel.isNotEmpty()) { "Refusing to delete workspace root" }
            pool.withSftp(root) { sftp, target ->
                val sftpTarget = sftpPath(target, rel)
                val attrs = lstatOrNull(sftp, sftpTarget) ?: return@withSftp false
                if (attrs.isDir) {
                    require(recursive) { "Directory delete requires recursive = true" }
                    deleteTreeSftp(sftp, sftpTarget)
                } else {
                    sftp.rm(SshRemotePaths.sftpLiteral(sftpTarget))
                }
                true
            }
        }
    }

    override suspend fun deleteFiles(
        root: String,
        paths: List<String>,
        area: WorkspaceStorageArea,
    ): WorkspaceDeleteResult = withContext(Dispatchers.IO) {
        if (area == WorkspaceStorageArea.LINUX) {
            throw UnsupportedOperationException("Remote workspace has no local Linux area")
        }
        withSuspendingRootLock(root) {
            coroutineContext.ensureActive()
            require(paths.isNotEmpty()) { "Nothing selected to delete" }
            val normalized = paths.map { rel ->
                val clean = SshRemotePaths.normalizeRelative(rel)
                require(clean.isNotEmpty()) { "Refusing to delete workspace root" }
                clean
            }.distinct().sortedBy { it.length }

            val deduplicated = mutableListOf<String>()
            for (p in normalized) {
                if (deduplicated.none { p == it || p.startsWith("$it/") }) {
                    deduplicated += p
                }
            }

            pool.withSftp(root) { sftp, target ->
                // Validate symlinks upfront before deleting anything.
                for (rel in deduplicated) {
                    val attrs = lstatOrNull(sftp, sftpPath(target, rel))
                    if (attrs != null && attrs.isLink) {
                        throw WorkspaceFileOperationException(
                            WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED,
                            "Symbolic links cannot be deleted here: $rel",
                        )
                    }
                }
                val deleted = mutableListOf<String>()
                val failures = mutableListOf<WorkspaceDeleteItemResult>()
                for (rel in deduplicated) {
                    coroutineContext.ensureActive()
                    try {
                        val sftpTarget = sftpPath(target, rel)
                        val attrs = lstatOrNull(sftp, sftpTarget)
                        when {
                            attrs == null -> deleted += rel
                            attrs.isDir -> {
                                deleteTreeSftp(sftp, sftpTarget)
                                deleted += rel
                            }
                            else -> {
                                sftp.rm(SshRemotePaths.sftpLiteral(sftpTarget))
                                deleted += rel
                            }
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
            pool.withSftp(root) { sftp, sshTarget ->
                val srcRel = SshRemotePaths.normalizeRelative(source)
                val dstRel = SshRemotePaths.normalizeRelative(target)
                require(srcRel.isNotEmpty()) { "Refusing to move workspace root" }
                require(dstRel.isNotEmpty()) { "Invalid target path" }
                require(dstRel != srcRel && !dstRel.startsWith("$srcRel/")) { "Cannot move $source into itself" }
                val srcSftp = sftpPath(sshTarget, srcRel)
                val dstSftp = sftpPath(sshTarget, dstRel)
                val srcAttrs = lstatOrNull(sftp, srcSftp)
                    ?: throw WorkspaceFileOperationException(WorkspaceFileOperationException.FILE_NOT_FOUND, "Source does not exist: $source")
                // On a case-insensitive PC (Windows, default macOS) `Chapter1.md` finds `chapter1.md` itself: that is a
                // rename of the same file, not a clash with another one.
                val dstAttrs = lstatOrNull(sftp, dstSftp)
                    ?.takeUnless { dstRel.equals(srcRel, ignoreCase = true) && !isListedExactly(sftp, dstSftp) }
                require(overwrite || dstAttrs == null) { "Target already exists: $target" }
                val dstParent = dstRel.substringBeforeLast('/', "")
                if (dstParent.isNotEmpty()) ensureDirs(sftp, sftpPath(sshTarget, dstParent))
                when {
                    dstAttrs != null -> replaceByRename(sftp, srcSftp, dstSftp, dstAttrs)
                    dstRel.equals(srcRel, ignoreCase = true) -> {
                        val tmp = siblingTemp(dstSftp)
                        sftp.rename(SshRemotePaths.sftpLiteral(srcSftp), SshRemotePaths.sftpLiteral(tmp))
                        try {
                            sftp.rename(SshRemotePaths.sftpLiteral(tmp), SshRemotePaths.sftpLiteral(dstSftp))
                        } catch (t: Throwable) {
                            runCatching { sftp.rename(SshRemotePaths.sftpLiteral(tmp), SshRemotePaths.sftpLiteral(srcSftp)) }
                            throw t
                        }
                    }
                    else -> sftp.rename(SshRemotePaths.sftpLiteral(srcSftp), SshRemotePaths.sftpLiteral(dstSftp))
                }
                val finalAttrs = statOrNull(sftp, dstSftp) ?: srcAttrs
                WorkspaceFileEntry(
                    path = dstRel,
                    name = dstRel.substringAfterLast('/'),
                    isDirectory = finalAttrs.isDir,
                    sizeBytes = if (finalAttrs.isReg) finalAttrs.size else 0L,
                    updatedAt = finalAttrs.mTime * 1000L,
                )
            }
        }

    override fun copyFile(root: String, source: String, target: String): WorkspaceFileEntry =
        withRootLock(root) {
            pool.withSftp(root) { sftp, sshTarget ->
                val srcRel = SshRemotePaths.normalizeRelative(source)
                val dstRel = SshRemotePaths.normalizeRelative(target)
                require(srcRel.isNotEmpty()) { "Refusing to copy workspace root" }
                require(dstRel.isNotEmpty()) { "Invalid target path" }
                require(dstRel != srcRel && !dstRel.startsWith("$srcRel/")) { "Cannot copy a directory into itself" }
                val srcSftp = sftpPath(sshTarget, srcRel)
                val dstSftp = sftpPath(sshTarget, dstRel)
                val srcAttrs = lstatOrNull(sftp, srcSftp)
                    ?: throw WorkspaceFileOperationException(WorkspaceFileOperationException.FILE_NOT_FOUND, "Source does not exist: $source")
                if (lstatOrNull(sftp, dstSftp) != null) throw WorkspaceFileAlreadyExistsException()
                val dstParent = dstRel.substringBeforeLast('/', "")
                if (dstParent.isNotEmpty()) {
                    val parentAttrs = lstatOrNull(sftp, sftpPath(sshTarget, dstParent))
                    require(parentAttrs != null && parentAttrs.isDir) { "Target parent does not exist: $target" }
                }
                copyRemoteTree(sftp, srcSftp, dstSftp, srcAttrs)
                val finalAttrs = statOrNull(sftp, dstSftp) ?: srcAttrs
                WorkspaceFileEntry(
                    path = dstRel,
                    name = dstRel.substringAfterLast('/'),
                    isDirectory = finalAttrs.isDir,
                    sizeBytes = if (finalAttrs.isReg) finalAttrs.size else 0L,
                    updatedAt = finalAttrs.mTime * 1000L,
                )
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
        require(paths.isNotEmpty()) { "Nothing selected" }
        val dstDirRel = SshRemotePaths.normalizeRelative(targetDir)
        val cleanPaths = paths.map { SshRemotePaths.normalizeRelative(it) }.filter { it.isNotEmpty() }.distinct()
        val results = ArrayList<WorkspaceTransferItemResult>(cleanPaths.size)
        for ((idx, srcRel) in cleanPaths.withIndex()) {
            coroutineContext.ensureActive()
            val name = srcRel.substringAfterLast('/')
            onProgress(WorkspaceTransferProgress(idx, cleanPaths.size, name))
            results += try {
                if (sourceRoot == targetRoot) {
                    val srcParent = srcRel.substringBeforeLast('/', "")
                    if (mode == WorkspaceTransferMode.MOVE && srcParent == dstDirRel) {
                        throw WorkspaceFileOperationException(
                            WorkspaceFileOperationException.TRANSFER_SAME_LOCATION,
                            "Item is already in the destination folder: $srcRel",
                        )
                    }
                    pool.withSftp(sourceRoot) { sftp, sshTarget ->
                        if (dstDirRel.isNotEmpty()) {
                            val dAttrs = statOrNull(sftp, sftpPath(sshTarget, dstDirRel))
                            require(dAttrs != null && dAttrs.isDir) { "Target directory does not exist: $targetDir" }
                        }
                        if (dstDirRel == srcRel || dstDirRel.startsWith("$srcRel/")) {
                            throw WorkspaceFileOperationException(
                                WorkspaceFileOperationException.TRANSFER_INTO_ITSELF,
                                "Cannot transfer a directory into itself: $srcRel",
                            )
                        }
                        val srcSftp = sftpPath(sshTarget, srcRel)
                        val srcAttrs = lstatOrNull(sftp, srcSftp)
                            ?: throw WorkspaceFileOperationException(WorkspaceFileOperationException.FILE_NOT_FOUND, "Missing source: $srcRel")
                        val dstRel = findAvailableName(sftp, sshTarget, dstDirRel, name, isDirectory = srcAttrs.isDir)
                        val dstSftp = sftpPath(sshTarget, dstRel)
                        if (mode == WorkspaceTransferMode.MOVE) {
                            sftp.rename(SshRemotePaths.sftpLiteral(srcSftp), SshRemotePaths.sftpLiteral(dstSftp))
                        } else {
                            copyRemoteTree(sftp, srcSftp, dstSftp, srcAttrs)
                        }
                        WorkspaceTransferItemResult(
                            source = srcRel,
                            target = dstRel,
                            isDirectory = srcAttrs.isDir,
                            renamed = dstRel.substringAfterLast('/') != name,
                        )
                    }
                } else {
                    transferCrossBackendViaSftp(sourceRoot, srcRel, targetRoot, dstDirRel, mode)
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
        if (area == WorkspaceStorageArea.LINUX) throw UnsupportedOperationException("Remote workspace has no local Linux area")
        val job = coroutineContext[Job]
        withSuspendingRootLock(root) {
            val baseCanonical = sourceRoot.canonicalFile
            val dstDirRel = SshRemotePaths.normalizeRelative(targetDir)
            val results = ArrayList<WorkspaceTransferItemResult>(paths.size)
            pool.withSftp(root) { sftp, sshTarget ->
                if (dstDirRel.isNotEmpty()) ensureDirs(sftp, sftpPath(sshTarget, dstDirRel))
                for ((idx, rel) in paths.withIndex()) {
                    if (job?.isActive == false) throw CancellationException()
                    val clean = SshRemotePaths.normalizeRelative(rel)
                    val srcFile = File(baseCanonical, clean).canonicalFile
                    val name = srcFile.name
                    onProgress(WorkspaceTransferProgress(idx, paths.size, name))
                    results += try {
                        require(srcFile.path.startsWith(baseCanonical.path + File.separator) && srcFile.exists()) {
                            "Source missing: $rel"
                        }
                        val dstRel = findAvailableName(sftp, sshTarget, dstDirRel, name, isDirectory = srcFile.isDirectory)
                        if (srcFile.isDirectory) {
                            ensureDirs(sftp, sftpPath(sshTarget, dstRel))
                            uploadLocalTree(sftp, srcFile, sshTarget, dstRel)
                        } else {
                            srcFile.inputStream().use { input ->
                                streamUploadToTarget(sftp, sftpPath(sshTarget, dstRel), dstRel, input)
                            }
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
        if (area == WorkspaceStorageArea.LINUX) throw UnsupportedOperationException("Remote workspace has no local Linux area")
        withSuspendingRootLock(root) {
            pool.withSftp(root) { sftp, sshTarget ->
                val dstDirRel = SshRemotePaths.normalizeRelative(targetDir)
                if (dstDirRel.isNotEmpty()) ensureDirs(sftp, sftpPath(target = sshTarget, relative = dstDirRel))
                val dstRel = findAvailableName(sftp, sshTarget, dstDirRel, name, isDirectory = true)
                onProgress(WorkspaceTransferProgress(0, 1, name))
                ensureDirs(sftp, sftpPath(sshTarget, dstRel))
                uploadLocalTree(sftp, sourceDir.canonicalFile, sshTarget, dstRel)
                WorkspaceTransferItemResult(
                    source = name,
                    target = dstRel,
                    isDirectory = true,
                    renamed = dstRel.substringAfterLast('/') != name,
                )
            }
        }
    }

    override fun glob(root: String, pattern: String, path: String): List<WorkspaceFileEntry> {
        require(pattern.isNotBlank()) { "Glob pattern is required" }
        val matcher = FileSystems.getDefault().getPathMatcher("glob:$pattern")
        return pool.withSftp(root) { sftp, target ->
            val startRel = SshRemotePaths.normalizeRelative(path)
            val startAttrs = statOrNull(sftp, sftpPath(target, startRel))
                ?: throw IllegalArgumentException("Path does not exist: $path")
            require(startAttrs.isDir) { "Path is not a directory: $path" }
            val results = mutableListOf<WorkspaceFileEntry>()
            walkRemote(sftp, target, startRel) { entry, _ ->
                if (results.size >= config.maxListEntries) return@walkRemote false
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
        val options = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
        val matcher = if (regex) Regex(query, options) else Regex(Regex.escape(query), options)
        val includeMatcher = includeGlob?.takeIf { it.isNotBlank() }?.let {
            FileSystems.getDefault().getPathMatcher("glob:$it")
        }
        return pool.withSftp(root) { sftp, target ->
            val startRel = SshRemotePaths.normalizeRelative(path)
            val startAttrs = statOrNull(sftp, sftpPath(target, startRel))
                ?: throw IllegalArgumentException("Path does not exist: $path")
            val results = mutableListOf<WorkspaceSearchMatch>()
            fun searchEntry(path: String) {
                if (includeMatcher != null && !includeMatcher.matches(FileSystems.getDefault().getPath(path))) return
                try {
                    val input = sftp.get(SshRemotePaths.sftpLiteral(sftpPath(target, path)))
                    // The SSH backend has always used String.lineSequence(), which includes the final empty line.
                    results.collectTextMatches(path, input, matcher, config.maxSearchResults, includeTrailingEmptyLine = true)
                } catch (_: SftpException) {
                    return
                } catch (_: IOException) {
                    return
                }
            }
            if (startAttrs.isReg) {
                searchEntry(startRel)
            } else {
                walkRemote(sftp, target, startRel) { entry, attrs ->
                    if (results.size >= config.maxSearchResults) return@walkRemote false
                    if (attrs.isReg) searchEntry(entry.path)
                    results.size < config.maxSearchResults
                }
            }
            results
        }
    }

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
        // Pure syntax pre-check before opening a remote exec channel (rejects NUL, `..`, `C:foo`).
        require('\u0000' !in cwd) { "Invalid working directory" }
        val preUnified = cwd.replace('\\', '/').trim()
        if (SshRemotePaths.isWindowsDriveRelativePath(preUnified)) {
            throw IllegalArgumentException("Drive-relative Windows working directory is not allowed: $cwd")
        }
        require(preUnified.split('/').none { it == ".." }) { "Working directory escapes workspace root: $cwd" }
        val opened = pool.openExecChannel(root)
        val channel = opened.channel
        try {
            val effectiveRel = SshRemotePaths.resolveRemoteCommandCwd(
                opened.target.config.remotePath,
                cwd,
                mounts.filesScope,
            )
            val workingRemotePath = SshRemotePaths.joinRemote(opened.target.config.remotePath, effectiveRel)
            val wrappedCommand = wrapRemoteCommand(workingRemotePath, command, opened.shellKind)
            channel.setPty(false)
            channel.setCommand(wrappedCommand)
            val stdoutStream = channel.inputStream
            val stderrStream = channel.errStream
            val stdinStream = if (stdin != null) channel.outputStream else null
            opened.connect()

            if (stdinStream != null && stdin != null) {
                thread(name = "ssh-exec-stdin", isDaemon = true) {
                    runCatching {
                        stdinStream.write(stdin)
                        stdinStream.flush()
                        stdinStream.close()
                    }
                }
            } else {
                runCatching { channel.outputStream.close() }
            }

            val stdoutCapture = BoundedStreamCollector(MAX_COMMAND_OUTPUT_BYTES)
            val stderrCapture = BoundedStreamCollector(MAX_COMMAND_OUTPUT_BYTES)
            val outThread = thread(name = "ssh-exec-stdout", isDaemon = true) { stdoutCapture.drain(stdoutStream) }
            val errThread = thread(name = "ssh-exec-stderr", isDaemon = true) { stderrCapture.drain(stderrStream) }

            val deadline = System.currentTimeMillis() + timeoutMillis.coerceAtLeast(1L)
            var timedOut = false
            while (channel.isConnected && !channel.isClosed) {
                if (System.currentTimeMillis() >= deadline) {
                    timedOut = true
                    runCatching { channel.sendSignal("KILL") }
                    runCatching { channel.disconnect() }
                    break
                }
                Thread.sleep(25)
            }
            outThread.join(1_000)
            errThread.join(1_000)

            val stdoutRes = stdoutCapture.snapshot()
            val stderrRes = stderrCapture.snapshot()
            val exitCode = if (timedOut) -1 else channel.exitStatus
            return WorkspaceCommandResult(
                exitCode = exitCode,
                stdout = stdoutRes.text,
                stderr = stderrRes.text,
                timedOut = timedOut,
                truncated = stdoutRes.truncated || stderrRes.truncated,
                stdoutTruncated = stdoutRes.truncated,
                stderrTruncated = stderrRes.truncated,
            )
        } finally {
            runCatching { channel.disconnect() }
            opened.release()
        }
    }

    override fun installRootfs(root: String, url: String, onProgress: (RootfsInstallProgress) -> Unit) = Unit

    override fun openShell(root: String, request: WorkspaceShellRequest): WorkspacePty {
        val scope = request.mounts.filesScope
        val opened = pool.openShellChannel(root)
        val channel = opened.channel
        return try {
            val initialCwd = SshRemotePaths.joinRemote(opened.target.config.remotePath, scope.orEmpty())
            SshPtySession(
                channel = channel,
                connectChannel = opened::connect,
                releaseHandle = opened::release,
                initialCwd = initialCwd,
                rows = request.rows,
                columns = request.columns,
                extraEnv = request.extraEnv,
                shellKind = opened.shellKind,
                requireInitialCwd = request.requireInitialCwd,
            )
        } catch (t: Throwable) {
            runCatching { channel.disconnect() }
            opened.release()
            throw t
        }
    }

    inner class FreehandRemote(
        private val root: String,
        private val endpoint: SshEndpointConfig,
        private val cwd: String?,
        filesScope: String?,
        token: String,
    ) {
        private val relative = WorkspaceFilesScope.normalize(cwd).orEmpty()
        val directory = "/tmp/rikkihub-freehand-$token"
        val base = SshRemotePaths.normalizeRemoteBase(endpoint.remotePath)
        val working = SshRemotePaths.joinRemote(base, relative)
        private lateinit var bash: String

        init {
            require(filesScope == null) { "SSH 无法将命令权限限制在所选子目录。仍可使用文件功能。" }
            require(token.matches(Regex("[0-9a-f-]{32,64}")))
            require(!endpoint.trustedFingerprint.isNullOrBlank() && base.startsWith('/')) {
                "请先核对 SSH 主机身份并选择 POSIX 目录。"
            }
            require(base != "/" && !directory.startsWith("$base/") && !base.startsWith(directory)) {
                "SSH 工作区内没有独立的临时交换位置。"
            }
        }

        private fun verifyTarget(target: SshTarget) {
            check(target.config == endpoint) { "SSH 目标已变化，请重新发送。" }
        }

        private fun <T> transfer(block: (ChannelSftp) -> T): T = pool.withSftp(root) { sftp, target ->
            verifyTarget(target)
            block(sftp)
        }

        private fun checkWorkingDirectory() = pool.withSftp(root) { sftp, target ->
            verifyTarget(target)
            val canonical = if (relative.isNotEmpty()) verifyTrustedScopeDir(sftp, target, relative) else {
                check(statOrNull(sftp, base)?.isDir == true) { "SSH 工作目录不存在。" }
                sftp.realpath(base)
            }
            check(canonical == working) { "SSH 工作目录与所选目录不一致。" }
        }

        fun preflight() {
            verifyTarget(pool.requireTarget(root))
            check(supportsPersistentPosixShell(root)) { "Freehand 需要 POSIX Shell 和 Bash。" }
            checkWorkingDirectory()
            val probe = executeCommand(root,
                """test "${'$'}(pwd -P)" = ${SshRemotePaths.shellQuote(working)} || exit 126
                   |test -w /tmp && test -x /tmp || exit 125
                   |command -v bash && bash -c 'exit 0'""".trimMargin(),
                cwd.orEmpty(), 12_000, null, WorkspaceMountSelection(exposedTargets = emptySet()), false)
            check(probe.exitCode != 125) { "SSH 临时目录不可写。" }
            check(probe.exitCode != 126) { "SSH 工作目录不可用。" }
            check(probe.exitCode == 0) { "SSH 目标无法运行 Bash，请检查安装与连接。" }
            bash = probe.stdout.trimEnd().lineSequence().last()
            check(bash.startsWith('/')) { "SSH Bash 路径无效。" }
            transfer { sftp ->
                val probeDir = "$directory-probe"
                sftp.mkdir(probeDir)
                try {
                    sftp.chmod(448, SshRemotePaths.sftpLiteral(probeDir))
                    check(sftp.realpath(probeDir) == probeDir) { "SSH 与 SFTP 临时目录不一致。" }
                } finally {
                    sftp.rmdir(SshRemotePaths.sftpLiteral(probeDir))
                }
            }
        }

        fun create() = transfer { sftp ->
            sftp.mkdir(directory)
            sftp.chmod(448, SshRemotePaths.sftpLiteral(directory))
            checkDirectory(sftp)
            sftp.mkdir("$directory/outputs")
        }

        private fun checkDirectory(sftp: ChannelSftp) {
            val attrs = lstatOrNull(sftp, directory)
            check(attrs != null && attrs.isDir && !attrs.isLink && attrs.permissions and 511 == 448 &&
                sftp.realpath(directory) == directory) { "SSH 临时交换目录不可用。" }
        }

        fun upload(relativePath: String, input: InputStream, size: Long) = transfer { sftp ->
            checkDirectory(sftp)
            require(relativePath == "transcript.json" || relativePath.matches(Regex("outputs/[0-9a-f-]+[.](stdout|stderr)")))
            if (relativePath.startsWith("outputs/")) {
                check(lstatOrNull(sftp, "$directory/outputs")?.isDir == true && sftp.realpath("$directory/outputs") == "$directory/outputs")
            }
            val path = "$directory/$relativePath"
            if (lstatOrNull(sftp, path) != null) sftp.rm(SshRemotePaths.sftpLiteral(path))
            sftp.put(input, SshRemotePaths.sftpLiteral(path))
            check(lstatOrNull(sftp, path)?.size == size) { "SSH 文件传输长度不一致。" }
        }

        private fun <T> withDownload(path: String, read: (ChannelSftp, String, Long) -> T): T = transfer { sftp ->
            require(path.split('/').none { it == ".." } && '\u0000' !in path)
            val file = if (path.startsWith("/workspace/")) "$base/${path.removePrefix("/workspace/")}" else path
            if (file.startsWith("$directory/")) checkDirectory(sftp) else require(file.startsWith("$base/"))
            val attrs = lstatOrNull(sftp, file)
            require(attrs?.isReg == true && sftp.realpath(file) == file)
            read(sftp, file, attrs.size)
        }

        fun download(path: String, maxBytes: Long): ByteArray = withDownload(path) { sftp, file, _ ->
            readBoundedSftpBytes(sftp, file, maxBytes)
        }

        fun download(path: String, output: OutputStream) = withDownload(path) { sftp, file, expected ->
            val received = sftp.get(SshRemotePaths.sftpLiteral(file)).use { it.copyTo(output) }
            check(received == expected) { "SSH 文件传输长度不一致。" }
        }

        fun cleanup() = transfer { sftp ->
            if (lstatOrNull(sftp, directory) != null) {
                checkDirectory(sftp)
                deleteTreeSftp(sftp, directory)
            }
        }

        fun start(command: String): WorkspaceSubprocess {
            checkWorkingDirectory()
            transfer(::checkDirectory)
            val opened = pool.openExecChannel(root)
            return try {
                verifyTarget(opened.target)
                check(opened.shellKind == RemoteShellKind.POSIX)
                SshSubprocess(opened.channel, opened::connect, opened::release,
                    freehandRemoteCommand(directory, working, bash, command))
            } catch (failure: Throwable) {
                runCatching { opened.channel.disconnect() }
                opened.release()
                throw failure
            }
        }
    }

    override fun openSubprocess(root: String, request: WorkspaceSubprocessRequest): WorkspaceSubprocess {
        require(request.agyRevisionInbox == null) { "Antigravity history revisions require a local workspace" }
        val scope = request.mounts.filesScope
        val opened = pool.openExecChannel(root)
        val channel = opened.channel
        return try {
            val relCwd = when {
                request.cwd != null -> {
                    val resolved = SshRemotePaths.resolveRemoteRelativeFromGuestPath(
                        opened.target.config.remotePath,
                        request.cwd,
                        scope,
                    )
                    resolved ?: scope.orEmpty()
                }
                scope != null -> scope
                else -> ""
            }
            val workingRemote = SshRemotePaths.joinRemote(opened.target.config.remotePath, relCwd)
            val wrapped = wrapRemoteSubprocess(workingRemote, request.command, opened.shellKind)
            SshSubprocess(channel, opened::connect, opened::release, wrapped, request.env)
        } catch (t: Throwable) {
            runCatching { channel.disconnect() }
            opened.release()
            throw t
        }
    }

    override fun supportsPersistentPosixShell(root: String): Boolean =
        pool.detectRemoteShell(root) == RemoteShellKind.POSIX

    override fun nonPosixRemoteShellLabel(root: String): String? = when (pool.detectRemoteShell(root)) {
        RemoteShellKind.POSIX -> null
        RemoteShellKind.WINDOWS_CMD -> "Windows cmd.exe"
        RemoteShellKind.WINDOWS_POWERSHELL -> "Windows PowerShell"
        RemoteShellKind.UNKNOWN -> "unknown remote shell"
    }

    // ---- Internal SFTP primitives ---------------------------------

    override fun checkFileChanged(
        root: String,
        path: String,
        expectedRevision: String,
        area: WorkspaceStorageArea,
    ): WorkspaceTextSnapshot? {
        if (area == WorkspaceStorageArea.LINUX) throw UnsupportedOperationException("Remote workspace has no local Linux area")
        val maxBytes = maxOf(config.maxReadBytes, config.maxWriteBytes)
        return pool.withSftp(root) { sftp, target ->
            val rel = SshRemotePaths.normalizeRelative(path)
            val sftpTarget = sftpPath(target, rel)
            val bytes = try {
                readBoundedSftpBytes(sftp, sftpTarget, maxBytes)
            } catch (e: WorkspaceFileOperationException) {
                when (e.code) {
                    WorkspaceFileOperationException.FILE_NOT_FOUND,
                    WorkspaceFileOperationException.FILE_NOT_FILE,
                    WorkspaceFileOperationException.CONTENT_TOO_LARGE,
                    -> return@withSftp null
                    else -> throw e
                }
            }
            val actualRev = workspaceRevision(bytes)
            if (actualRev == expectedRevision) return@withSftp null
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
    }

    internal fun sftpPath(target: SshTarget, relative: String): String {
        val base = SshRemotePaths.toSftpPath(target.config.remotePath).trimEnd('/')
        val exact = SshRemotePaths.normalizeRelative(relative)
        return if (exact.isEmpty()) base.ifEmpty { "/" } else "$base/$exact"
    }

    internal fun lstatOrNull(sftp: ChannelSftp, path: String): SftpATTRS? = try {
        sftp.lstat(SshRemotePaths.sftpLiteral(path))
    } catch (e: SftpException) {
        if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw e
    }

    internal fun statOrNull(sftp: ChannelSftp, path: String): SftpATTRS? = try {
        sftp.stat(SshRemotePaths.sftpLiteral(path))
    } catch (e: SftpException) {
        if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw e
    }

    internal fun listRemoteRaw(sftp: ChannelSftp, sftpDir: String): List<ChannelSftp.LsEntry> {
        @Suppress("UNCHECKED_CAST")
        val vec = sftp.ls(SshRemotePaths.sftpLiteral(sftpDir)) as java.util.Vector<ChannelSftp.LsEntry>
        return vec.toList()
    }

    internal fun normalizeCanonicalSftpPath(path: String): String {
        val slash = path.replace('\\', '/')
        val withLeading = if (slash.length >= 2 && slash[0].isLetter() && slash[1] == ':') "/$slash" else slash
        val segments = withLeading.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty()) return "/"
        val joined = "/" + segments.joinToString("/")
        return if (segments.size == 1 && segments[0].length == 2 && segments[0][0].isLetter() && segments[0][1] == ':') {
            "$joined/"
        } else {
            joined
        }
    }

    private fun canonicalComparable(path: String): String {
        val norm = normalizeCanonicalSftpPath(path)
        return if (norm.length >= 3 && norm[0] == '/' && norm[1].isLetter() && norm[2] == ':') {
            "/${norm[1].lowercaseChar()}${norm.substring(2)}"
        } else {
            norm
        }
    }

    internal fun canonicalPathsEqual(a: String, b: String): Boolean =
        canonicalComparable(a) == canonicalComparable(b)

    internal fun isWithinCanonicalDir(canonicalTarget: String, canonicalAnchor: String): Boolean {
        val t = canonicalComparable(canonicalTarget)
        val a = canonicalComparable(canonicalAnchor)
        if (t == a) return true
        val prefix = if (a.endsWith("/")) a else "$a/"
        return t.startsWith(prefix)
    }

    internal fun relativePathUnderCanonical(canonicalTarget: String, canonicalBase: String): String {
        val t = canonicalComparable(canonicalTarget)
        val b = canonicalComparable(canonicalBase)
        if (t == b) return ""
        val prefix = if (b.endsWith("/")) b else "$b/"
        require(t.startsWith(prefix)) { "Path escapes canonical root" }
        return normalizeCanonicalSftpPath(canonicalTarget).substring(prefix.length).trim('/')
    }

    /**
     * Establishes the trusted canonical scope directory anchored at `realpath(remoteBase)`.
     * Walks every segment of [scope] with `lstat`, rejecting any missing, non-directory, or symlink segment.
     */
    internal fun verifyTrustedScopeDir(sftp: ChannelSftp, target: SshTarget, scope: String): String {
        val baseSftp = sftpPath(target, "")
        val baseAttrs = statOrNull(sftp, baseSftp)
        if (baseAttrs == null || !baseAttrs.isDir) {
            throw IllegalArgumentException(WorkspaceFilesScope.UNAVAILABLE_MESSAGE)
        }
        val canonicalBase = normalizeCanonicalSftpPath(sftp.realpath(baseSftp))
        val scopeSegments = scope.split('/').filter { it.isNotEmpty() && it != "." }
        if (scopeSegments.isEmpty()) {
            throw IllegalArgumentException(WorkspaceFilesScope.UNAVAILABLE_MESSAGE)
        }
        var curRel = ""
        for (segment in scopeSegments) {
            curRel = if (curRel.isEmpty()) segment else "$curRel/$segment"
            val attrs = lstatOrNull(sftp, sftpPath(target, curRel))
            if (attrs == null || attrs.isLink || !attrs.isDir) {
                throw IllegalArgumentException(WorkspaceFilesScope.UNAVAILABLE_MESSAGE)
            }
        }
        val canonicalScope = normalizeCanonicalSftpPath(sftp.realpath(sftpPath(target, scope)))
        if (!isWithinCanonicalDir(canonicalScope, canonicalBase) || canonicalPathsEqual(canonicalScope, canonicalBase)) {
            throw IllegalArgumentException(WorkspaceFilesScope.UNAVAILABLE_MESSAGE)
        }
        return canonicalScope
    }

    /**
     * Validates a scoped relative path [rel] under [scope] inside an active SFTP callback.
     * Rejects any symlink in existing parent segments or leaf and ensures resolved paths stay inside `canonicalScope`.
     */
    internal fun verifyScopedSftpPath(
        sftp: ChannelSftp,
        target: SshTarget,
        scope: String,
        rel: String,
        mode: ScopedSftpCheckMode,
    ): String {
        val canonicalScope = verifyTrustedScopeDir(sftp, target, scope)
        require(WorkspaceFilesScope.contains(scope, rel)) { WorkspaceFilesScope.outsideMessage(scope) }
        val tailSegments = if (rel == scope) {
            emptyList()
        } else {
            rel.removePrefix("$scope/").split('/').filter { it.isNotEmpty() && it != "." }
        }
        var curRel = scope
        var lastExistingSftp = sftpPath(target, scope)
        for ((index, segment) in tailSegments.withIndex()) {
            val isLeaf = index == tailSegments.lastIndex
            curRel = "$curRel/$segment"
            val curSftp = sftpPath(target, curRel)
            val attrs = lstatOrNull(sftp, curSftp)
            if (attrs != null) {
                if (attrs.isLink) {
                    throw IllegalArgumentException("Symbolic link is not allowed inside scoped directory: $rel")
                }
                lastExistingSftp = curSftp
                if (!isLeaf && !attrs.isDir) {
                    when (mode) {
                        ScopedSftpCheckMode.STAT -> break
                        ScopedSftpCheckMode.READ_OR_LIST, ScopedSftpCheckMode.WRITE_OR_CREATE ->
                            throw IllegalArgumentException("Parent path is not a directory: $rel")
                    }
                }
            } else {
                break
            }
        }
        val canonicalExisting = normalizeCanonicalSftpPath(sftp.realpath(lastExistingSftp))
        if (!isWithinCanonicalDir(canonicalExisting, canonicalScope)) {
            throw IllegalArgumentException(WorkspaceFilesScope.outsideMessage(scope))
        }
        return canonicalScope
    }

    private fun ensureDirsNoSymlinks(
        sftp: ChannelSftp,
        target: SshTarget,
        parentRel: String,
        scope: String,
        canonicalScope: String,
    ) {
        require(WorkspaceFilesScope.contains(scope, parentRel)) { WorkspaceFilesScope.outsideMessage(scope) }
        if (parentRel == scope) return
        val tailSegments = parentRel.removePrefix("$scope/").split('/').filter { it.isNotEmpty() && it != "." }
        var curRel = scope
        for (segment in tailSegments) {
            curRel = "$curRel/$segment"
            val curSftp = sftpPath(target, curRel)
            val existing = lstatOrNull(sftp, curSftp)
            if (existing == null) {
                runCatching { sftp.mkdir(curSftp) }.onFailure { err ->
                    val after = lstatOrNull(sftp, curSftp)
                    if (after == null || after.isLink || !after.isDir) throw err
                }
            } else if (existing.isLink) {
                throw WorkspaceFileOperationException(
                    WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED,
                    "Parent directory contains symbolic link: $curRel",
                )
            } else if (!existing.isDir) {
                throw IOException("Path exists and is not a directory: $curRel")
            }
            val canonicalCur = normalizeCanonicalSftpPath(sftp.realpath(curSftp))
            if (!isWithinCanonicalDir(canonicalCur, canonicalScope)) {
                throw IllegalArgumentException(WorkspaceFilesScope.outsideMessage(scope))
            }
        }
    }

    internal fun listRemoteDir(
        sftp: ChannelSftp,
        sftpDir: String,
        relPrefix: String,
        skipSymlinks: Boolean = false,
    ): List<WorkspaceFileEntry> =
        listRemoteRaw(sftp, sftpDir)
            .asSequence()
            .filter { it.filename != "." && it.filename != ".." }
            .filter { !it.filename.startsWith(".l2s.") && !it.filename.startsWith(TMP_PREFIX) }
            .filter { !skipSymlinks || !it.attrs.isLink }
            .map { entry ->
                val childRel = if (relPrefix.isEmpty()) entry.filename else "$relPrefix/${entry.filename}"
                val isDir = entry.attrs.isDir || (entry.attrs.isLink && statOrNull(sftp, "${sftpDir.trimEnd('/')}/${entry.filename}")?.isDir == true)
                WorkspaceFileEntry(
                    path = childRel,
                    name = entry.filename,
                    isDirectory = isDir,
                    sizeBytes = if (isDir) 0L else entry.attrs.size,
                    updatedAt = entry.attrs.mTime * 1000L,
                    symbolicLink = entry.attrs.isLink,
                )
            }
            .sortedWith(compareBy<WorkspaceFileEntry> { !it.isDirectory }.thenBy { it.name.lowercase() }.thenBy { it.name })
            .toList()

    internal fun ensureDirs(sftp: ChannelSftp, sftpDir: String) {
        if (statOrNull(sftp, sftpDir)?.isDir == true) return
        val slash = sftpDir.replace('\\', '/')
        val isWin = SshRemotePaths.isWindowsDrivePath(slash)
        val parts = slash.trimStart('/').split('/').filter { it.isNotEmpty() }
        var cur = if (isWin) "" else ""
        for ((index, part) in parts.withIndex()) {
            cur = if (cur.isEmpty()) "/$part" else "$cur/$part"
            if (isWin && index == 0 && part.length == 2 && part[1] == ':') {
                // Drive letter segment `/C:` cannot be mkdir'd.
                continue
            }
            val existing = statOrNull(sftp, cur)
            if (existing == null) {
                runCatching { sftp.mkdir(cur) }.onFailure { err ->
                    if (statOrNull(sftp, cur)?.isDir != true) throw err
                }
            } else if (!existing.isDir) {
                throw IOException("Path exists and is not a directory: $cur")
            }
        }
    }

    internal fun atomicPutFile(
        sftp: ChannelSftp, sftpTarget: String, rel: String, bytes: ByteArray,
        beforeReplace: () -> Unit = {},
    ): WorkspaceFileEntry {
        val parentDir = sftpTarget.substringBeforeLast('/', "/")
        val tmpName = newTempName()
        val tmpPath = "${parentDir.trimEnd('/')}/$tmpName"
        return withActiveTempPath(tmpPath) {
            try {
                ByteArrayInputStream(bytes).use { input ->
                    sftp.put(input, SshRemotePaths.sftpLiteral(tmpPath), ChannelSftp.OVERWRITE)
                }
                val writtenAttrs = statOrNull(sftp, tmpPath)
                    ?: throw IOException("Remote temp file missing after upload: $rel")
                if (writtenAttrs.size != bytes.size.toLong()) {
                    throw IOException("Incomplete remote write (${writtenAttrs.size}/${bytes.size} bytes): $rel")
                }
                beforeReplace()
                replaceFromTemp(sftp, tmpPath, sftpTarget)
                cleanupOldTemps(sftp, parentDir, TempFileKind.ATOMIC_16)
                val finalAttrs = statOrNull(sftp, sftpTarget) ?: writtenAttrs
                WorkspaceFileEntry(
                    path = rel,
                    name = rel.substringAfterLast('/'),
                    isDirectory = false,
                    sizeBytes = finalAttrs.size,
                    updatedAt = finalAttrs.mTime * 1000L,
                )
            } catch (t: Throwable) {
                runCatching { sftp.rm(SshRemotePaths.sftpLiteral(tmpPath)) }
                throw t
            }
        }
    }

    internal fun deleteTreeSftp(sftp: ChannelSftp, sftpPath: String) {
        val attrs = lstatOrNull(sftp, sftpPath) ?: return
        if (attrs.isLink || !attrs.isDir) {
            sftp.rm(SshRemotePaths.sftpLiteral(sftpPath))
            return
        }
        val children = listRemoteRaw(sftp, sftpPath)
            .filter { it.filename != "." && it.filename != ".." }
        for (child in children) {
            val childPath = "${sftpPath.trimEnd('/')}/${child.filename}"
            if (child.attrs.isLink || !child.attrs.isDir) {
                sftp.rm(SshRemotePaths.sftpLiteral(childPath))
            } else {
                deleteTreeSftp(sftp, childPath)
            }
        }
        sftp.rmdir(SshRemotePaths.sftpLiteral(sftpPath))
    }

    /** Whether the parent of [sftpPath] lists an entry with exactly its name (not just one equal to it ignoring case). */
    internal fun isListedExactly(sftp: ChannelSftp, sftpPath: String): Boolean {
        val name = sftpPath.substringAfterLast('/')
        val parent = SshRemotePaths.parentRemotePath(sftpPath) ?: "/"
        return listRemoteRaw(sftp, parent).any { it.filename == name }
    }

    internal fun siblingTemp(sftpPath: String): String = "${sftpPath.substringBeforeLast('/', "")}/$TMP_PREFIX${randomHex(6)}"

    /** Moves [srcPath] over the existing [targetPath]: the target is set aside first and dropped only once the move succeeded. */
    private fun replaceByRename(sftp: ChannelSftp, srcPath: String, targetPath: String, targetAttrs: SftpATTRS) {
        val backupPath = siblingTemp(targetPath)
        withActiveTempPath(backupPath) {
            sftp.rename(SshRemotePaths.sftpLiteral(targetPath), SshRemotePaths.sftpLiteral(backupPath))
            try {
                sftp.rename(SshRemotePaths.sftpLiteral(srcPath), SshRemotePaths.sftpLiteral(targetPath))
            } catch (t: Throwable) {
                runCatching { sftp.rename(SshRemotePaths.sftpLiteral(backupPath), SshRemotePaths.sftpLiteral(targetPath)) }
                throw t
            }
            runCatching {
                if (targetAttrs.isDir && !targetAttrs.isLink) deleteTreeSftp(sftp, backupPath) else sftp.rm(SshRemotePaths.sftpLiteral(backupPath))
            }
        }
    }

    internal fun replaceFromTemp(sftp: ChannelSftp, tmpPath: String, targetPath: String) {
        try {
            sftp.rename(SshRemotePaths.sftpLiteral(tmpPath), SshRemotePaths.sftpLiteral(targetPath))
        } catch (firstError: SftpException) {
            val existing = lstatOrNull(sftp, targetPath)
            if (existing == null || existing.isDir) throw firstError
            val backupPath = siblingTemp(targetPath)
            withActiveTempPath(backupPath) {
                sftp.rename(SshRemotePaths.sftpLiteral(targetPath), SshRemotePaths.sftpLiteral(backupPath))
                try {
                    sftp.rename(SshRemotePaths.sftpLiteral(tmpPath), SshRemotePaths.sftpLiteral(targetPath))
                    runCatching { sftp.rm(SshRemotePaths.sftpLiteral(backupPath)) }
                } catch (secondError: Throwable) {
                    runCatching { sftp.rename(SshRemotePaths.sftpLiteral(backupPath), SshRemotePaths.sftpLiteral(targetPath)) }
                    throw secondError
                }
            }
        }
    }

    internal enum class TempFileKind {
        /** 16-hex atomic write/upload temp files created by [newTempName]. */
        ATOMIC_16,
        /** 12-hex sibling/backup temp files created by [siblingTemp]. */
        SIBLING_12,
        /** 64-hex resumable publishFile temp tokens. */
        RESUMABLE_64,
    }

    internal fun <T> withActiveTempPath(path: String, block: () -> T): T {
        activeTempPaths.add(path)
        return try {
            block()
        } finally {
            activeTempPaths.remove(path)
        }
    }

    internal fun cleanupOldTemps(
        sftp: ChannelSftp,
        sftpDir: String,
        kind: TempFileKind = TempFileKind.ATOMIC_16,
        nowSeconds: Long = System.currentTimeMillis() / 1000L,
    ) {
        val cutoffSec = nowSeconds - TEMP_MAX_AGE_SECONDS
        val effectiveDir = sftpDir.ifEmpty { "/" }
        val dirPrefix = effectiveDir.trimEnd('/')
        runCatching {
            listRemoteRaw(sftp, effectiveDir)
                .asSequence()
                .filter { entry ->
                    if (!isCleanupCandidateTempName(entry.filename, kind)) return@filter false
                    val attrs = entry.attrs ?: return@filter false
                    if ((attrs.flags and SftpATTRS.SSH_FILEXFER_ATTR_PERMISSIONS) == 0 ||
                        (attrs.flags and SftpATTRS.SSH_FILEXFER_ATTR_ACMODTIME) == 0
                    ) {
                        return@filter false
                    }
                    if (attrs.isLink || !attrs.isReg) return@filter false
                    val mtimeSec = attrs.mTime.toLong() and 0xffffffffL
                    mtimeSec <= cutoffSec
                }
                .forEach { entry ->
                    val fullPath = "$dirPrefix/${entry.filename}"
                    if (fullPath !in activeTempPaths) {
                        runCatching { sftp.rm(SshRemotePaths.sftpLiteral(fullPath)) }
                    }
                }
        }
    }

    internal data class StagedRemoteUpload(
        val tmpPath: String,
        val byteCount: Long,
        val sha256: String,
        val writtenAttrs: SftpATTRS,
    )

    internal fun stageLocalFileUpload(
        sftp: ChannelSftp,
        parentDir: String,
        rel: String,
        localFile: File,
        maxBytes: Long? = null,
        expectedSize: Long? = null,
        expectedSha256: String? = null,
    ): StagedRemoteUpload {
        val tmpPath = "${parentDir.trimEnd('/')}/${newTempName()}"
        return withActiveTempPath(tmpPath) {
            try {
                var byteCount = 0L
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                sftp.put(SshRemotePaths.sftpLiteral(tmpPath), ChannelSftp.OVERWRITE).use { out ->
                    java.io.BufferedInputStream(localFile.inputStream(), 64 * 1024).use { input ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n > 0) {
                                byteCount += n
                                if (maxBytes != null && byteCount > maxBytes) {
                                    throw WorkspaceFileOperationException(
                                        WorkspaceFileOperationException.CONTENT_TOO_LARGE,
                                        "File exceeds remote sync limit: $rel",
                                    )
                                }
                                digest.update(buf, 0, n)
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
                val actualSha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                if (expectedSize != null && byteCount != expectedSize) {
                    throw IOException("Local file changed size during upload ($byteCount/$expectedSize bytes): $rel")
                }
                if (expectedSha256 != null && actualSha != expectedSha256) {
                    throw IOException("Local file changed content during upload: $rel")
                }
                val writtenAttrs = statOrNull(sftp, tmpPath)
                    ?: throw IOException("Remote temp file missing after stream upload: $rel")
                if (writtenAttrs.size != byteCount) {
                    throw IOException("Incomplete remote stream upload (${writtenAttrs.size}/$byteCount bytes): $rel")
                }
                StagedRemoteUpload(
                    tmpPath = tmpPath,
                    byteCount = byteCount,
                    sha256 = actualSha,
                    writtenAttrs = writtenAttrs,
                )
            } catch (t: Throwable) {
                runCatching { sftp.rm(SshRemotePaths.sftpLiteral(tmpPath)) }
                throw t
            }
        }
    }

    internal fun atomicPutLocalFile(
        sftp: ChannelSftp,
        sftpTarget: String,
        rel: String,
        localFile: File,
        maxBytes: Long? = null,
        expectedSize: Long? = null,
        expectedSha256: String? = null,
    ): WorkspaceFileEntry {
        val parentDir = sftpTarget.substringBeforeLast('/', "/")
        val staged = stageLocalFileUpload(
            sftp = sftp,
            parentDir = parentDir,
            rel = rel,
            localFile = localFile,
            maxBytes = maxBytes,
            expectedSize = expectedSize,
            expectedSha256 = expectedSha256,
        )
        return withActiveTempPath(staged.tmpPath) {
            try {
                replaceFromTemp(sftp, staged.tmpPath, sftpTarget)
                cleanupOldTemps(sftp, parentDir, TempFileKind.ATOMIC_16)
                val finalAttrs = statOrNull(sftp, sftpTarget) ?: staged.writtenAttrs
                WorkspaceFileEntry(
                    path = rel,
                    name = rel.substringAfterLast('/'),
                    isDirectory = false,
                    sizeBytes = finalAttrs.size,
                    updatedAt = finalAttrs.mTime * 1000L,
                )
            } catch (t: Throwable) {
                runCatching { sftp.rm(SshRemotePaths.sftpLiteral(staged.tmpPath)) }
                throw t
            }
        }
    }

    private fun streamUploadToTarget(
        sftp: ChannelSftp,
        sftpTarget: String,
        rel: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry {
        val parentDir = sftpTarget.substringBeforeLast('/', "/")
        val tmpPath = "${parentDir.trimEnd('/')}/${newTempName()}"
        return withActiveTempPath(tmpPath) {
            try {
                var byteCount = 0L
                sftp.put(SshRemotePaths.sftpLiteral(tmpPath), ChannelSftp.OVERWRITE).use { out ->
                    inputStream.use { input ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n > 0) {
                                out.write(buf, 0, n)
                                byteCount += n
                            }
                        }
                    }
                }
                val writtenAttrs = statOrNull(sftp, tmpPath)
                    ?: throw IOException("Remote temp file missing after stream upload: $rel")
                if (writtenAttrs.size != byteCount) {
                    throw IOException("Incomplete remote stream upload (${writtenAttrs.size}/$byteCount bytes): $rel")
                }
                replaceFromTemp(sftp, tmpPath, sftpTarget)
                val finalAttrs = statOrNull(sftp, sftpTarget) ?: writtenAttrs
                WorkspaceFileEntry(
                    path = rel,
                    name = rel.substringAfterLast('/'),
                    isDirectory = false,
                    sizeBytes = finalAttrs.size,
                    updatedAt = finalAttrs.mTime * 1000L,
                )
            } catch (t: Throwable) {
                runCatching { sftp.rm(SshRemotePaths.sftpLiteral(tmpPath)) }
                throw t
            }
        }
    }

    private fun uploadLocalTree(sftp: ChannelSftp, localDir: File, target: SshTarget, remoteRel: String) {
        val children = localDir.listFiles().orEmpty()
        for (child in children) {
            if (Files.isSymbolicLink(child.toPath())) continue
            val childRel = if (remoteRel.isEmpty()) child.name else "$remoteRel/${child.name}"
            val childSftp = sftpPath(target, childRel)
            if (child.isDirectory) {
                ensureDirs(sftp, childSftp)
                uploadLocalTree(sftp, child, target, childRel)
            } else if (child.isFile) {
                child.inputStream().use { input ->
                    streamUploadToTarget(sftp, childSftp, childRel, input)
                }
            }
        }
    }

    private fun copyRemoteTree(sftp: ChannelSftp, srcSftp: String, dstSftp: String, srcAttrs: SftpATTRS) {
        if (srcAttrs.isDir) {
            sftp.mkdir(dstSftp)
            for (child in listRemoteRaw(sftp, srcSftp)) {
                if (child.filename == "." || child.filename == ".." || child.attrs.isLink) continue
                copyRemoteTree(
                    sftp,
                    "${srcSftp.trimEnd('/')}/${child.filename}",
                    "${dstSftp.trimEnd('/')}/${child.filename}",
                    child.attrs,
                )
            }
        } else if (srcAttrs.isReg) {
            val tmpPath = "${dstSftp.substringBeforeLast('/', "/")}/${newTempName()}"
            val stageFile = Files.createTempFile(localTempRoot.apply { mkdirs() }.toPath(), "ssh-cp-", ".tmp").toFile()
            withActiveTempPath(tmpPath) {
                try {
                    stageFile.outputStream().use { localOut -> sftp.get(SshRemotePaths.sftpLiteral(srcSftp), localOut) }
                    stageFile.inputStream().use { localIn -> sftp.put(localIn, SshRemotePaths.sftpLiteral(tmpPath), ChannelSftp.OVERWRITE) }
                    replaceFromTemp(sftp, tmpPath, dstSftp)
                } catch (t: Throwable) {
                    runCatching { sftp.rm(SshRemotePaths.sftpLiteral(tmpPath)) }
                    throw t
                } finally {
                    runCatching { stageFile.delete() }
                }
            }
        }
    }

    private fun findAvailableName(
        sftp: ChannelSftp,
        target: SshTarget,
        dirRel: String,
        name: String,
        isDirectory: Boolean,
    ): String {
        val baseRel = if (dirRel.isEmpty()) name else "$dirRel/$name"
        if (lstatOrNull(sftp, sftpPath(target, baseRel)) == null) return baseRel
        var n = 1
        while (true) {
            val candidateName = WorkspaceNames.fitConflictName(name, n++, isDirectory = isDirectory)
            val candidateRel = if (dirRel.isEmpty()) candidateName else "$dirRel/$candidateName"
            if (lstatOrNull(sftp, sftpPath(target, candidateRel)) == null) return candidateRel
        }
    }

    private fun walkRemote(
        sftp: ChannelSftp,
        target: SshTarget,
        relDir: String,
        onEntry: (WorkspaceFileEntry, SftpATTRS) -> Boolean,
    ): Boolean {
        val rawEntries = listRemoteRaw(sftp, sftpPath(target, relDir))
        val candidates = ArrayList<Pair<WorkspaceFileEntry, SftpATTRS>>(rawEntries.size)
        for (raw in rawEntries) {
            val name = raw.filename
            if (name == "." || name == "..") continue
            if (name == ".git" || name == "node_modules") continue
            if (name.startsWith(".l2s.") || name.startsWith(TMP_PREFIX)) continue
            val childRel = if (relDir.isEmpty()) name else "$relDir/$name"
            val attrs = if (hasUsableWalkAttrs(raw.attrs)) {
                raw.attrs
            } else {
                lstatOrNull(sftp, sftpPath(target, childRel)) ?: continue
            }
            if (attrs.isLink) continue
            if (!attrs.isDir && !attrs.isReg) continue
            val entry = WorkspaceFileEntry(
                path = childRel,
                name = name,
                isDirectory = attrs.isDir,
                sizeBytes = if (attrs.isDir) 0L else attrs.size,
                updatedAt = (attrs.mTime.toLong() and 0xffffffffL) * 1000L,
                symbolicLink = false,
            )
            candidates += entry to attrs
        }
        candidates.sortWith(
            compareBy<Pair<WorkspaceFileEntry, SftpATTRS>> { !it.first.isDirectory }
                .thenBy { it.first.name.lowercase() }
                .thenBy { it.first.name },
        )
        for ((entry, attrs) in candidates) {
            if (!onEntry(entry, attrs)) return false
            if (entry.isDirectory) {
                val dirAttrs = lstatOrNull(sftp, sftpPath(target, entry.path)) ?: continue
                if (dirAttrs.isLink || !dirAttrs.isDir) continue
                if (!walkRemote(sftp, target, entry.path, onEntry)) return false
            }
        }
        return true
    }

    private fun hasUsableWalkAttrs(attrs: SftpATTRS?): Boolean {
        if (attrs == null) return false
        if ((attrs.flags and SftpATTRS.SSH_FILEXFER_ATTR_PERMISSIONS) == 0) return false
        if (attrs.isLink) return true
        if (attrs.isDir) return (attrs.flags and SftpATTRS.SSH_FILEXFER_ATTR_ACMODTIME) != 0
        if (attrs.isReg) {
            return (attrs.flags and SftpATTRS.SSH_FILEXFER_ATTR_SIZE) != 0 &&
                (attrs.flags and SftpATTRS.SSH_FILEXFER_ATTR_ACMODTIME) != 0 &&
                attrs.size >= 0L
        }
        return false
    }

    private fun readBoundedSftpBytes(sftp: ChannelSftp, sftpFile: String, maxBytes: Long): ByteArray {
        val attrs = lstatOrNull(sftp, sftpFile)
            ?: throw WorkspaceFileOperationException(WorkspaceFileOperationException.FILE_NOT_FOUND, "File does not exist")
        val resolved = if (attrs.isLink) statOrNull(sftp, sftpFile) else attrs
        if (resolved == null) throw WorkspaceFileOperationException(WorkspaceFileOperationException.FILE_NOT_FOUND, "File does not exist")
        if (!resolved.isReg) throw WorkspaceFileOperationException(WorkspaceFileOperationException.FILE_NOT_FILE, "Path is not a file")
        if (resolved.size > maxBytes) {
            throw WorkspaceFileOperationException(WorkspaceFileOperationException.CONTENT_TOO_LARGE, "Text content is too large")
        }
        val out = ByteArrayOutputStream(resolved.size.toInt().coerceAtLeast(256))
        sftp.get(SshRemotePaths.sftpLiteral(sftpFile)).use { input ->
            val buffer = ByteArray(8192)
            var count = 0L
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                count += n
                if (count > maxBytes) {
                    throw WorkspaceFileOperationException(WorkspaceFileOperationException.CONTENT_TOO_LARGE, "Text content is too large")
                }
                out.write(buffer, 0, n)
            }
        }
        return out.toByteArray()
    }

    private fun transferCrossBackendViaSftp(
        sourceRoot: String,
        srcRel: String,
        targetRoot: String,
        dstDirRel: String,
        mode: WorkspaceTransferMode,
    ): WorkspaceTransferItemResult {
        val name = srcRel.substringAfterLast('/')
        val stageDir = Files.createTempDirectory(localTempRoot.apply { mkdirs() }.toPath(), "ssh-xfer-").toFile()
        try {
            val localItem = File(stageDir, name)
            var isDir = false
            pool.withSftp(sourceRoot) { sftp, srcTarget ->
                val srcSftp = sftpPath(srcTarget, srcRel)
                val attrs = lstatOrNull(sftp, srcSftp)
                    ?: throw WorkspaceFileOperationException(WorkspaceFileOperationException.FILE_NOT_FOUND, "Missing source: $srcRel")
                if (attrs.isLink) {
                    throw WorkspaceFileOperationException(WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED, "Symbolic links cannot be transferred")
                }
                isDir = attrs.isDir
                downloadTree(sftp, srcSftp, localItem, attrs)
            }
            val dstRel = pool.withSftp(targetRoot) { sftp, dstTarget ->
                if (dstDirRel.isNotEmpty()) ensureDirs(sftp, sftpPath(dstTarget, dstDirRel))
                val resolvedRel = findAvailableName(sftp, dstTarget, dstDirRel, name, isDirectory = isDir)
                if (isDir) {
                    ensureDirs(sftp, sftpPath(dstTarget, resolvedRel))
                    uploadLocalTree(sftp, localItem, dstTarget, resolvedRel)
                } else {
                    localItem.inputStream().use { input ->
                        streamUploadToTarget(sftp, sftpPath(dstTarget, resolvedRel), resolvedRel, input)
                    }
                }
                resolvedRel
            }
            if (mode == WorkspaceTransferMode.MOVE) {
                deleteFile(sourceRoot, srcRel, recursive = isDir, area = WorkspaceStorageArea.FILES)
            }
            return WorkspaceTransferItemResult(
                source = srcRel,
                target = dstRel,
                isDirectory = isDir,
                renamed = dstRel.substringAfterLast('/') != name,
            )
        } finally {
            stageDir.deleteRecursively()
        }
    }

    /** Copies [path] (a file, or a folder with everything in it; links skipped) of the PC folder to [localTarget]. */
    /**
     * Streams [sftpFile] into a fresh temp file in [tempDir], hashing on the way; returns the file and its SHA-256.
     * [maxBytes] caps the download; `null` downloads any size.
     */
    internal fun downloadRemoteToTempFile(
        sftp: ChannelSftp,
        sftpFile: String,
        expectedSize: Long,
        tempDir: File?,
        maxBytes: Long?,
    ): Pair<File, String> {
        val dir = tempDir?.apply { mkdirs() } ?: error("Missing temp directory for remote download")
        val tmp = File.createTempFile(".sync-", ".tmp", dir)
        try {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            var count = 0L
            var localWriteError: Throwable? = null
            BufferedOutputStream(tmp.outputStream(), 16 * 1024).use { buffered ->
                val boundedOutput = object : OutputStream() {
                    override fun write(b: Int) {
                        write(byteArrayOf(b.toByte()), 0, 1)
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if (len <= 0) return
                        count += len
                        if (maxBytes != null && count > maxBytes) {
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

    fun downloadToHost(root: String, path: String, localTarget: File) = pool.withSftp(root) { sftp, target ->
        val sftpSource = sftpPath(target, SshRemotePaths.normalizeRelative(path))
        val attrs = lstatOrNull(sftp, sftpSource)
            ?: throw WorkspaceFileOperationException(WorkspaceFileOperationException.FILE_NOT_FOUND, "Missing source: $path")
        if (attrs.isLink) {
            throw WorkspaceFileOperationException(WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED, "Symbolic links cannot be transferred")
        }
        downloadTree(sftp, sftpSource, localTarget, attrs)
    }

    internal fun downloadTree(sftp: ChannelSftp, sftpPath: String, localTarget: File, attrs: SftpATTRS) {
        if (attrs.isDir) {
            localTarget.mkdirs()
            for (child in listRemoteRaw(sftp, sftpPath)) {
                if (child.filename == "." || child.filename == ".." || child.attrs.isLink) continue
                downloadTree(
                    sftp,
                    "${sftpPath.trimEnd('/')}/${child.filename}",
                    File(localTarget, child.filename),
                    child.attrs,
                )
            }
        } else if (attrs.isReg) {
            localTarget.parentFile?.mkdirs()
            localTarget.outputStream().use { out -> sftp.get(SshRemotePaths.sftpLiteral(sftpPath), out) }
        }
    }

    private fun wrapRemoteCommand(workingRemotePath: String, command: String, shellKind: RemoteShellKind): String =
        when (shellKind) {
            RemoteShellKind.POSIX -> {
                val shellPath = SshRemotePaths.toShellCwd(workingRemotePath)
                "cd ${SshRemotePaths.shellQuote(shellPath)} || exit 1\n$command"
            }
            RemoteShellKind.WINDOWS_CMD -> {
                val winPath = SshRemotePaths.toWindowsShellCwd(workingRemotePath)
                require('"' !in winPath && '\r' !in winPath && '\n' !in winPath) {
                    "Unsupported characters in Windows remote path"
                }
                "(cd /d \"$winPath\" || exit /b 1) & $command"
            }
            RemoteShellKind.WINDOWS_POWERSHELL -> {
                val winPath = SshRemotePaths.toWindowsShellCwd(workingRemotePath)
                "Set-Location -LiteralPath ${SshRemotePaths.powerShellQuote(winPath)} -ErrorAction Stop\n$command"
            }
            RemoteShellKind.UNKNOWN -> throw SshOperationException(
                SshOperationException.Reason.CONNECTION_FAILED,
                "Could not determine the remote Windows shell dialect (cmd.exe / PowerShell)",
            )
        }

    private fun wrapRemoteSubprocess(workingRemotePath: String, args: List<String>, shellKind: RemoteShellKind): String {
        require(args.isNotEmpty()) { "Subprocess command is required" }
        return when (shellKind) {
            RemoteShellKind.POSIX -> {
                val shellPath = SshRemotePaths.toShellCwd(workingRemotePath)
                val cmdString = args.joinToString(" ") { SshRemotePaths.shellQuote(it) }
                "cd ${SshRemotePaths.shellQuote(shellPath)} || exit 1\nexec $cmdString"
            }
            RemoteShellKind.WINDOWS_CMD -> {
                val winPath = SshRemotePaths.toWindowsShellCwd(workingRemotePath)
                require('"' !in winPath && '\r' !in winPath && '\n' !in winPath) {
                    "Unsupported characters in Windows remote path"
                }
                val cmdString = args.joinToString(" ") { SshRemotePaths.cmdQuoteArg(it) }
                "(cd /d \"$winPath\" || exit /b 1) & $cmdString"
            }
            RemoteShellKind.WINDOWS_POWERSHELL -> {
                val winPath = SshRemotePaths.toWindowsShellCwd(workingRemotePath)
                val cmdString = args.joinToString(" ") { SshRemotePaths.powerShellQuote(it) }
                "Set-Location -LiteralPath ${SshRemotePaths.powerShellQuote(winPath)} -ErrorAction Stop\n& $cmdString\nexit \$LASTEXITCODE"
            }
            RemoteShellKind.UNKNOWN -> throw SshOperationException(
                SshOperationException.Reason.CONNECTION_FAILED,
                "Could not determine the remote Windows shell dialect (cmd.exe / PowerShell)",
            )
        }
    }

    private fun commonParent(a: String, b: String): String {
        val partsA = if (a.isEmpty()) emptyList() else a.split('/')
        val partsB = if (b.isEmpty()) emptyList() else b.split('/')
        val len = minOf(partsA.size, partsB.size)
        var common = 0
        while (common < len && partsA[common] == partsB[common]) common++
        return partsA.take(common).joinToString("/")
    }

    private enum class RemoteHashTool {
        SHA256SUM,
        SHASUM,
        UNAVAILABLE,
    }

    private class CachedRemoteHashCapability(
        val sessionRef: WeakReference<Session>,
        val endpointConfig: SshEndpointConfig,
        val canonicalBase: String,
        val tool: RemoteHashTool,
    )

    private fun remoteSha256RegularFileOrNull(
        root: String,
        sftp: ChannelSftp,
        target: SshTarget,
        remote: String,
        attrs: SftpATTRS,
    ): String? {
        if (attrs.isLink || !attrs.isReg) return null
        if (SshRemotePaths.isWindowsDrivePath(target.config.remotePath)) return null
        val session = runCatching { sftp.session }.getOrNull() ?: return null
        if (!session.isConnected) return null
        val canonicalBase = try {
            normalizeCanonicalSftpPath(sftp.realpath(sftpPath(target, "")))
        } catch (_: Exception) {
            return null
        }
        val canonicalRemote = try {
            normalizeCanonicalSftpPath(sftp.realpath(remote))
        } catch (_: Exception) {
            return null
        }
        if (!canonicalBase.startsWith("/") || !canonicalRemote.startsWith("/") ||
            '\u0000' in canonicalBase || '\u0000' in canonicalRemote ||
            SshRemotePaths.isWindowsDrivePath(canonicalBase) || SshRemotePaths.isWindowsDrivePath(canonicalRemote) ||
            !isWithinCanonicalDir(canonicalRemote, canonicalBase)
        ) {
            return null
        }
        val tool = getOrProbeRemoteHashCapability(root, sftp, session, target, canonicalBase)
        if (tool == RemoteHashTool.UNAVAILABLE) return null

        val hashBin = when (tool) {
            RemoteHashTool.SHA256SUM -> "sha256sum"
            RemoteHashTool.SHASUM -> "shasum -a 256"
            RemoteHashTool.UNAVAILABLE -> return null
        }
        val qFile = SshRemotePaths.shellQuote(canonicalRemote)
        val cmd = "LC_ALL=C; export LC_ALL; f=$qFile; [ ! -L \"\$f\" ] && [ -f \"\$f\" ] || exit 66; exec $hashBin < \"\$f\""
        val timeoutMillis = ((attrs.size.coerceAtLeast(0L) / (1024L * 1024L) + 1L) * 500L)
            .coerceIn(REMOTE_HASH_MIN_TIMEOUT_MS, REMOTE_HASH_MAX_TIMEOUT_MS)

        val opened = try {
            pool.openExecChannel(root)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } catch (e: Exception) {
            if (e is JSchException && session.isConnected) {
                remoteHashCapabilities[root] = CachedRemoteHashCapability(
                    WeakReference(session), target.config, canonicalBase, RemoteHashTool.UNAVAILABLE,
                )
            }
            return null
        }
        if (opened.shellKind != RemoteShellKind.POSIX || opened.target != target ||
            runCatching { opened.channel.session === session }.getOrDefault(false).not()
        ) {
            runCatching { opened.channel.disconnect() }
            opened.release()
            return null
        }
        val result = try {
            execInternalReadOnly(
                opened = opened,
                command = cmd,
                timeoutMillis = timeoutMillis,
                maxStdoutBytes = REMOTE_HASH_STDOUT_MAX_BYTES,
                maxStderrBytes = REMOTE_HASH_STDERR_MAX_BYTES,
            )
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } catch (_: Exception) {
            return null
        }
        if (result.timedOut || result.truncated || result.exitCode != 0 || result.stderr.isNotEmpty()) {
            return null
        }
        return parseRemoteSha256Output(result.stdout)
    }

    private fun getOrProbeRemoteHashCapability(
        root: String,
        sftp: ChannelSftp,
        session: Session,
        target: SshTarget,
        canonicalBase: String,
    ): RemoteHashTool {
        remoteHashCapabilities[root]?.let { cached ->
            if (cached.sessionRef.get() === session &&
                cached.endpointConfig == target.config &&
                cached.canonicalBase == canonicalBase
            ) {
                return cached.tool
            }
        }
        val lock = remoteHashProbeLocks.computeIfAbsent(root) { Any() }
        return synchronized(lock) {
            remoteHashCapabilities[root]?.let { cached ->
                if (cached.sessionRef.get() === session &&
                    cached.endpointConfig == target.config &&
                    cached.canonicalBase == canonicalBase
                ) {
                    return@synchronized cached.tool
                }
            }
            val detected = probeRemoteHashCapability(root, sftp, session, target, canonicalBase)
            if (session.isConnected) {
                remoteHashCapabilities[root] = CachedRemoteHashCapability(
                    sessionRef = WeakReference(session),
                    endpointConfig = target.config,
                    canonicalBase = canonicalBase,
                    tool = detected,
                )
            }
            detected
        }
    }

    private fun probeRemoteHashCapability(
        root: String,
        sftp: ChannelSftp,
        session: Session,
        target: SshTarget,
        canonicalBase: String,
    ): RemoteHashTool {
        if (SshRemotePaths.isWindowsDrivePath(target.config.remotePath)) return RemoteHashTool.UNAVAILABLE
        val baseAttrs = runCatching { statOrNull(sftp, canonicalBase) }.getOrNull() ?: return RemoteHashTool.UNAVAILABLE
        if (!baseAttrs.isDir) return RemoteHashTool.UNAVAILABLE

        val qBase = SshRemotePaths.shellQuote(canonicalBase)
        val probeCmd = buildString {
            append("LC_ALL=C; export LC_ALL; unset GREP_OPTIONS TAR_OPTIONS\n")
            append("cd -P -- ").append(qBase).append(" 2>/dev/null || exit 11\n")
            append("[ \"\$(pwd -P)\" = ").append(qBase).append(" ] || exit 12\n")
            append("if BSTAT=\$(stat -c '%u:%g:%Y' -- ").append(qBase).append(" 2>/dev/null); then SM='gnu'\n")
            append("elif BSTAT=\$(stat -f '%u:%g:%m' -- ").append(qBase).append(" 2>/dev/null); then SM='bsd'\n")
            append("else BSTAT=''; SM='none'; fi\n")
            append("if command -v sha256sum >/dev/null 2>&1; then\n")
            append("  H1=\$(printf '' | sha256sum 2>/dev/null) || exit 14\n")
            append("  H2=\$(printf 'rikkihub-probe' | sha256sum 2>/dev/null) || exit 15\n")
            append("  printf 'TOOL=sha256sum\\nSTAT=%s\\nBSTAT=%s\\nH1=%s\\nH2=%s\\n' \"\$SM\" \"\$BSTAT\" \"\$H1\" \"\$H2\"\n")
            append("elif command -v shasum >/dev/null 2>&1; then\n")
            append("  H1=\$(printf '' | shasum -a 256 2>/dev/null) || exit 14\n")
            append("  H2=\$(printf 'rikkihub-probe' | shasum -a 256 2>/dev/null) || exit 15\n")
            append("  printf 'TOOL=shasum\\nSTAT=%s\\nBSTAT=%s\\nH1=%s\\nH2=%s\\n' \"\$SM\" \"\$BSTAT\" \"\$H1\" \"\$H2\"\n")
            append("else exit 13; fi")
        }

        val opened = try {
            pool.openExecChannel(root)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } catch (_: Exception) {
            return RemoteHashTool.UNAVAILABLE
        }
        if (opened.shellKind != RemoteShellKind.POSIX || opened.target != target ||
            runCatching { opened.channel.session === session }.getOrDefault(false).not()
        ) {
            runCatching { opened.channel.disconnect() }
            opened.release()
            return RemoteHashTool.UNAVAILABLE
        }
        val res = try {
            execInternalReadOnly(
                opened = opened,
                command = probeCmd,
                timeoutMillis = REMOTE_HASH_PROBE_TIMEOUT_MS,
                maxStdoutBytes = REMOTE_HASH_PROBE_STDOUT_MAX_BYTES,
                maxStderrBytes = REMOTE_HASH_PROBE_STDERR_MAX_BYTES,
            )
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } catch (_: Exception) {
            return RemoteHashTool.UNAVAILABLE
        }
        if (res.timedOut || res.truncated || res.exitCode != 0 || res.stderr.isNotEmpty()) {
            return RemoteHashTool.UNAVAILABLE
        }
        return parseRemoteHashProbeOutput(res.stdout, baseAttrs, canonicalBase)
    }

    private fun parseRemoteHashProbeOutput(
        stdout: String,
        baseAttrs: SftpATTRS,
        canonicalBase: String,
    ): RemoteHashTool {
        val body = when {
            stdout.endsWith("\r\n") -> stdout.dropLast(2)
            stdout.endsWith("\n") -> stdout.dropLast(1)
            else -> return RemoteHashTool.UNAVAILABLE
        }
        val lines = body.split('\n').map { it.removeSuffix("\r") }
        if (lines.size != 5) return RemoteHashTool.UNAVAILABLE
        val tool = when (lines[0]) {
            "TOOL=sha256sum" -> RemoteHashTool.SHA256SUM
            "TOOL=shasum" -> RemoteHashTool.SHASUM
            else -> return RemoteHashTool.UNAVAILABLE
        }
        val statMode = when (lines[1]) {
            "STAT=gnu" -> "gnu"
            "STAT=bsd" -> "bsd"
            "STAT=none" -> "none"
            else -> return RemoteHashTool.UNAVAILABLE
        }
        if (!lines[2].startsWith("BSTAT=") || !lines[3].startsWith("H1=") || !lines[4].startsWith("H2=")) {
            return RemoteHashTool.UNAVAILABLE
        }
        val bstat = lines[2].removePrefix("BSTAT=")
        val h1 = parseRemoteSha256Line(lines[3].removePrefix("H1=")) ?: return RemoteHashTool.UNAVAILABLE
        val h2 = parseRemoteSha256Line(lines[4].removePrefix("H2=")) ?: return RemoteHashTool.UNAVAILABLE
        if (h1 != EMPTY_SHA256 || h2 != PROBE_VECTOR_SHA256) return RemoteHashTool.UNAVAILABLE

        if (statMode == "none") {
            if (canonicalBase == "/") return RemoteHashTool.UNAVAILABLE
        } else {
            val parts = bstat.split(':')
            if (parts.size != 3) return RemoteHashTool.UNAVAILABLE
            val uid = parts[0].toLongOrNull() ?: return RemoteHashTool.UNAVAILABLE
            val gid = parts[1].toLongOrNull() ?: return RemoteHashTool.UNAVAILABLE
            val mtime = parts[2].toLongOrNull() ?: return RemoteHashTool.UNAVAILABLE
            if ((baseAttrs.flags and SftpATTRS.SSH_FILEXFER_ATTR_UIDGID) != 0) {
                if (uid != (baseAttrs.uId.toLong() and 0xffffffffL) ||
                    gid != (baseAttrs.gId.toLong() and 0xffffffffL)
                ) {
                    return RemoteHashTool.UNAVAILABLE
                }
            }
            if ((baseAttrs.flags and SftpATTRS.SSH_FILEXFER_ATTR_ACMODTIME) != 0) {
                if (abs(mtime - (baseAttrs.mTime.toLong() and 0xffffffffL)) > 1L) {
                    return RemoteHashTool.UNAVAILABLE
                }
            }
        }
        return tool
    }

    private fun execInternalReadOnly(
        opened: SshConnectionPool.OpenedChannel<ChannelExec>,
        command: String,
        timeoutMillis: Long,
        maxStdoutBytes: Int,
        maxStderrBytes: Int,
    ): WorkspaceCommandResult {
        val channel = opened.channel
        try {
            channel.setPty(false)
            channel.setCommand(command)
            val stdoutStream = channel.inputStream
            val stderrStream = channel.errStream
            opened.connect()
            runCatching { channel.outputStream.close() }

            val stdoutCapture = BoundedStreamCollector(maxStdoutBytes)
            val stderrCapture = BoundedStreamCollector(maxStderrBytes)
            val outThread = thread(name = "ssh-ro-stdout", isDaemon = true) { stdoutCapture.drain(stdoutStream) }
            val errThread = thread(name = "ssh-ro-stderr", isDaemon = true) { stderrCapture.drain(stderrStream) }

            val deadline = System.currentTimeMillis() + timeoutMillis.coerceAtLeast(1L)
            var timedOut = false
            while (channel.isConnected && !channel.isClosed) {
                if (System.currentTimeMillis() >= deadline) {
                    timedOut = true
                    runCatching { channel.sendSignal("KILL") }
                    runCatching { channel.disconnect() }
                    break
                }
                Thread.sleep(10)
            }
            outThread.join(1_000)
            errThread.join(1_000)

            val stdoutRes = stdoutCapture.snapshot()
            val stderrRes = stderrCapture.snapshot()
            val exitCode = if (timedOut) -1 else channel.exitStatus
            return WorkspaceCommandResult(
                exitCode = exitCode,
                stdout = stdoutRes.text,
                stderr = stderrRes.text,
                timedOut = timedOut,
                truncated = stdoutRes.truncated || stderrRes.truncated,
                stdoutTruncated = stdoutRes.truncated,
                stderrTruncated = stderrRes.truncated,
            )
        } finally {
            runCatching { channel.disconnect() }
            opened.release()
        }
    }

    private fun newTempName(): String = "$TMP_PREFIX${randomHex(8)}"

    private fun randomHex(bytes: Int): String =
        ByteArray(bytes).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }

    companion object {
        private const val TMP_PREFIX = ".rikkihub-tmp-"
        private const val TEMP_MAX_AGE_SECONDS = 24 * 60 * 60L
        private const val MAX_COMMAND_OUTPUT_BYTES = 128 * 1024
        private const val REMOTE_HASH_PROBE_TIMEOUT_MS = 3_000L
        private const val REMOTE_HASH_MIN_TIMEOUT_MS = 15_000L
        private const val REMOTE_HASH_MAX_TIMEOUT_MS = 120_000L
        private const val REMOTE_HASH_PROBE_STDOUT_MAX_BYTES = 4 * 1024
        private const val REMOTE_HASH_PROBE_STDERR_MAX_BYTES = 2 * 1024
        private const val REMOTE_HASH_STDOUT_MAX_BYTES = 256
        private const val REMOTE_HASH_STDERR_MAX_BYTES = 1024
        private const val EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        private const val PROBE_VECTOR_SHA256 = "5c0f4a03071b35f10955e1b98dd67e12423a3dd5021b50cee09f65dd4e0094f0"
        private val REMOTE_SHA256_STDIN_LINE_REGEX = Regex("^([0-9a-fA-F]{64})[ \\t]+-$")
        private val ATOMIC_TEMP_NAME_REGEX = Regex("^\\.rikkihub-tmp-[0-9a-f]{16}$")
        private val SIBLING_TEMP_NAME_REGEX = Regex("^\\.rikkihub-tmp-[0-9a-f]{12}$")
        private val RESUMABLE_TEMP_NAME_REGEX = Regex("^\\.rikkihub-tmp-[0-9a-f]{64}$")

        internal fun isCleanupCandidateTempName(name: String, kind: TempFileKind): Boolean = when (kind) {
            TempFileKind.ATOMIC_16 -> ATOMIC_TEMP_NAME_REGEX.matches(name)
            TempFileKind.SIBLING_12 -> SIBLING_TEMP_NAME_REGEX.matches(name)
            TempFileKind.RESUMABLE_64 -> RESUMABLE_TEMP_NAME_REGEX.matches(name)
        }

        internal fun parseRemoteSha256Output(stdout: String): String? {
            val line = when {
                stdout.endsWith("\r\n") -> stdout.dropLast(2)
                stdout.endsWith("\n") -> stdout.dropLast(1)
                else -> return null
            }
            if ('\n' in line || '\r' in line) return null
            return parseRemoteSha256Line(line)
        }

        private fun parseRemoteSha256Line(line: String): String? =
            REMOTE_SHA256_STDIN_LINE_REGEX.matchEntire(line)?.groupValues?.get(1)?.lowercase()
    }
}

private class BoundedStreamCollector(private val maxBytes: Int) {
    private val out = ByteArrayOutputStream()
    @Volatile
    private var truncated = false

    fun drain(stream: InputStream) {
        val buf = ByteArray(4096)
        runCatching {
            stream.use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    val remaining = maxBytes - out.size()
                    if (remaining > 0) {
                        val toWrite = minOf(n, remaining)
                        out.write(buf, 0, toWrite)
                        if (toWrite < n) truncated = true
                    } else {
                        truncated = true
                    }
                }
            }
        }
    }

    data class Snapshot(val text: String, val truncated: Boolean)

    fun snapshot(): Snapshot {
        val bytes = out.toByteArray()
        return Snapshot(bytes.toString(StandardCharsets.UTF_8), truncated)
    }
}
