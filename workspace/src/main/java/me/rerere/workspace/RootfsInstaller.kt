package me.rerere.workspace

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.GZIPInputStream
import kotlin.concurrent.withLock
import org.tukaani.xz.XZInputStream

class RootfsInstaller(
    private val manager: WorkspaceManager,
    private val patcher: RootfsPatcher = RootfsPatcher(),
) {
    fun install(
        root: String,
        url: String,
        onProgress: (RootfsInstallProgress) -> Unit = {},
    ) {
        require(url.isNotBlank()) { "Rootfs download url is required" }
        manager.ensureWorkspace(root)
        val linuxDir = manager.linuxDir(root)
        val stagingParent = linuxDir.parentFile ?: manager.workspaceDir(root)
        installTo(
            targetLinuxDir = linuxDir,
            stagingParentDir = stagingParent,
            primaryUrl = url,
            onProgress = onProgress,
        )
    }

    /**
     * Installs a rootfs archive into any [targetLinuxDir] using a two-step crash-recoverable atomic
     * directory swap inside [stagingParentDir], optional fallback URLs, SHA-256 verification, and
     * per-[cacheKey]-locked download caching under [cacheDir].
     */
    fun installTo(
        targetLinuxDir: File,
        stagingParentDir: File,
        primaryUrl: String,
        fallbackUrls: List<String> = emptyList(),
        expectedSha256: String? = null,
        cacheDir: File? = null,
        cacheKey: String? = null,
        writeTxnJournal: Boolean = false,
        onBeforeSwap: (() -> Unit)? = null,
        onProgress: (RootfsInstallProgress) -> Unit = {},
    ) {
        require(primaryUrl.isNotBlank()) { "Rootfs download url is required" }
        stagingParentDir.mkdirs()
        val format = ArchiveFormat.fromUrl(primaryUrl)
        val opId = UUID.randomUUID().toString().replace("-", "").take(12)
        val stagingDir = File(stagingParentDir, "${targetLinuxDir.name}.staging.$opId")
        val oldDir = File(stagingParentDir, "${targetLinuxDir.name}.old.$opId")
        val tempArchive = File(stagingParentDir, ".rootfs-download-$opId.${format.extension}")
        val urls = (listOf(primaryUrl) + fallbackUrls).filter { it.isNotBlank() }.distinct()
        val effectiveCacheKey = cacheKey?.takeIf { it.isNotBlank() }
            ?: "url-${sha256String(primaryUrl).take(24)}.${format.extension}"

        try {
            WorkspaceSafeDelete.deleteTreeNoFollow(stagingDir)
            stagingDir.mkdirs()

            if (cacheDir != null) {
                extractWithCache(
                    cacheDir = cacheDir,
                    cacheKey = effectiveCacheKey,
                    urls = urls,
                    format = format,
                    expectedSha256 = expectedSha256,
                    stagingDir = stagingDir,
                    onProgress = onProgress,
                )
            } else {
                downloadWithFallback(urls, tempArchive, expectedSha256, onProgress)
                extractTar(tempArchive, stagingDir, format, onProgress)
            }

            // Patch & mark complete BEFORE touching targetLinuxDir so live swap is instantaneously ready.
            patcher.patch(stagingDir)
            WorkspaceRuntimeTxn.markComplete(stagingDir)
            onBeforeSwap?.invoke()

            if (writeTxnJournal) {
                WorkspaceRuntimeTxn.writeAtomic(
                    stagingParentDir,
                    WorkspaceRuntimeTxn(
                        op = WorkspaceRuntimeTxn.OP_SWAP,
                        targetName = targetLinuxDir.name,
                        stagingName = stagingDir.name,
                        oldName = oldDir.name,
                    ),
                )
            }

            var movedOld = false
            if (targetLinuxDir.exists()) {
                require(targetLinuxDir.renameTo(oldDir)) {
                    "Failed to move existing rootfs out of the way: ${targetLinuxDir.name}"
                }
                movedOld = true
            }
            if (!stagingDir.renameTo(targetLinuxDir)) {
                if (movedOld && oldDir.exists()) {
                    oldDir.renameTo(targetLinuxDir)
                }
                if (writeTxnJournal) {
                    WorkspaceRuntimeTxn.delete(stagingParentDir)
                }
                error("Failed to move rootfs into target directory: ${targetLinuxDir.name}")
            }

            if (writeTxnJournal) {
                WorkspaceRuntimeTxn.delete(stagingParentDir)
            }
            ProotShellRunner.invalidatePatchedLinuxDir(targetLinuxDir)
            onProgress(RootfsInstallProgress(stage = RootfsInstallStage.INSTALLED))
        } finally {
            runCatching { tempArchive.delete() }
            WorkspaceSafeDelete.deleteTreeNoFollow(stagingDir)
            if (oldDir.exists() && WorkspaceManager.isUsableRootfs(targetLinuxDir)) {
                WorkspaceSafeDelete.deleteTreeNoFollow(oldDir)
            }
        }
    }

    private fun extractWithCache(
        cacheDir: File,
        cacheKey: String,
        urls: List<String>,
        format: ArchiveFormat,
        expectedSha256: String?,
        stagingDir: File,
        onProgress: (RootfsInstallProgress) -> Unit,
    ) {
        val cacheRoot = File(cacheDir, CACHE_SUBDIR).apply { mkdirs() }
        val cachedFile = File(cacheRoot, cacheKey)
        val lock = cacheLockFor(cacheKey)
        // Attempt 1: reuse cached archive if valid; if extract fails on a corrupt cached archive,
        // purge cache and re-download once.
        var triedCacheHit = false
        for (attempt in 0..1) {
            val archiveToExtract: File? = lock.withLock {
                if (attempt == 0 && cachedFile.isFile && cachedFile.length() > 0L) {
                    val hashOk = expectedSha256 == null ||
                        sha256File(cachedFile).equals(expectedSha256, ignoreCase = true)
                    if (hashOk) {
                        triedCacheHit = true
                        onProgress(
                            RootfsInstallProgress(
                                stage = RootfsInstallStage.EXTRACTING,
                                bytesRead = cachedFile.length(),
                                totalBytes = cachedFile.length(),
                            ),
                        )
                        cachedFile
                    } else {
                        cachedFile.delete()
                        null
                    }
                } else {
                    null
                }
            }

            if (archiveToExtract != null) {
                try {
                    lock.withLock {
                        extractTar(archiveToExtract, stagingDir, format, onProgress)
                    }
                    return
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Throwable) {
                    if (!triedCacheHit || attempt == 1) throw e
                    lock.withLock { runCatching { cachedFile.delete() } }
                    WorkspaceSafeDelete.cleanDirectoryContentsNoFollow(stagingDir)
                }
            }

            // Download outside cache read-only window, then atomically publish under cacheKey lock.
            val partFile = File(cacheRoot, "$cacheKey.part.${UUID.randomUUID().toString().take(8)}")
            try {
                downloadWithFallback(urls, partFile, expectedSha256, onProgress)
                lock.withLock {
                    if (!partFile.renameTo(cachedFile)) {
                        Files.move(
                            partFile.toPath(),
                            cachedFile.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        )
                    }
                    extractTar(cachedFile, stagingDir, format, onProgress)
                }
                return
            } finally {
                if (partFile.exists()) runCatching { partFile.delete() }
            }
        }
    }

    private fun downloadWithFallback(
        urls: List<String>,
        target: File,
        expectedSha256: String?,
        onProgress: (RootfsInstallProgress) -> Unit,
    ) {
        var lastError: Throwable? = null
        for (url in urls) {
            checkInterrupted()
            try {
                download(url, target, onProgress)
                if (expectedSha256 != null) {
                    val actual = sha256File(target)
                    require(actual.equals(expectedSha256, ignoreCase = true)) {
                        "Rootfs checksum mismatch for $url: expected $expectedSha256, got $actual"
                    }
                }
                return
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
                runCatching { target.delete() }
            }
        }
        throw lastError ?: IOException("Rootfs download failed")
    }

    private fun download(
        url: String,
        target: File,
        onProgress: (RootfsInstallProgress) -> Unit,
    ) {
        val rawConnection = URL(url).openConnection()
        require(rawConnection is HttpURLConnection) {
            "Rootfs download requires an HTTP(S) url: ${url.take(64)}"
        }
        val connection = rawConnection
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.instanceFollowRedirects = true
        // Connecting / waiting for headers / a stalled read do not react to Thread.interrupt(), so a
        // cancel (runInterruptible interrupts this thread) would wait for the timeouts. Abort the
        // connection from a watcher instead; the blocked call then fails and the cancel goes through.
        val downloader = Thread.currentThread()
        val watcher = Thread {
            try {
                while (true) {
                    if (downloader.isInterrupted) {
                        connection.disconnect()
                        return@Thread
                    }
                    Thread.sleep(CANCEL_POLL_MS)
                }
            } catch (_: InterruptedException) {
                // download finished
            }
        }.apply { isDaemon = true; name = "rootfs-download-cancel" }
        watcher.start()
        try {
            val code = connection.responseCode
            require(code in 200..299) { "Rootfs download failed: HTTP $code" }
            val totalBytes = connection.contentLengthLong.takeIf { it > 0 }
            target.parentFile?.mkdirs()
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var bytesRead = 0L
                    var lastReportBytes = 0L
                    while (true) {
                        checkInterrupted()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        bytesRead += read
                        if (bytesRead - lastReportBytes >= PROGRESS_STEP_BYTES || bytesRead == totalBytes) {
                            lastReportBytes = bytesRead
                            onProgress(
                                RootfsInstallProgress(
                                    stage = RootfsInstallStage.DOWNLOADING,
                                    bytesRead = bytesRead,
                                    totalBytes = totalBytes,
                                )
                            )
                        }
                    }
                    if (bytesRead == 0L) {
                        onProgress(
                            RootfsInstallProgress(
                                stage = RootfsInstallStage.DOWNLOADING,
                                bytesRead = 0,
                                totalBytes = totalBytes,
                            )
                        )
                    }
                }
            }
        } catch (error: java.io.IOException) {
            // The watcher aborted the connection: report it as the cancellation it is.
            if (downloader.isInterrupted) throw InterruptedException("Rootfs download cancelled")
            throw error
        } finally {
            watcher.interrupt()
            connection.disconnect()
        }
    }

    internal fun extractTar(
        archive: File,
        targetDir: File,
        format: ArchiveFormat = ArchiveFormat.fromFile(archive),
        onProgress: (RootfsInstallProgress) -> Unit,
    ) {
        format.wrapStream(BufferedInputStream(archive.inputStream())).use { input ->
            var entries = 0
            var pendingName: String? = null
            var pendingLinkName: String? = null
            var lastProgressAt = 0L
            while (true) {
                checkInterrupted()
                val rawHeader = input.readTarHeader() ?: break
                val header = rawHeader.copy(
                    name = pendingName ?: rawHeader.name,
                    linkName = pendingLinkName ?: rawHeader.linkName,
                )
                pendingName = null
                pendingLinkName = null
                if (header.name.isBlank()) {
                    input.skipFully(header.size.paddedTarSize())
                    continue
                }
                if (header.type == TarEntryType.LONG_NAME) {
                    pendingName = input.readExactly(header.size).toString(Charsets.UTF_8).trimEnd('\u0000', '\n')
                    input.skipFully(header.size.paddingSize())
                    continue
                }
                if (header.type == TarEntryType.LONG_LINK) {
                    pendingLinkName = input.readExactly(header.size).toString(Charsets.UTF_8).trimEnd('\u0000', '\n')
                    input.skipFully(header.size.paddingSize())
                    continue
                }
                if (header.type == TarEntryType.PAX) {
                    val pax = parsePax(input.readExactly(header.size).toString(Charsets.UTF_8))
                    pendingName = pax["path"]
                    pendingLinkName = pax["linkpath"]
                    input.skipFully(header.size.paddingSize())
                    continue
                }
                val target = targetDir.safeResolve(header.name)
                target.parentFile?.mkdirs()
                when (header.type) {
                    TarEntryType.DIRECTORY -> target.mkdirs()
                    TarEntryType.SYMLINK -> createSymlink(targetDir, target, header.linkName)
                    TarEntryType.HARDLINK -> createHardLink(targetDir, target, header.linkName)
                    TarEntryType.FILE -> {
                        target.outputStream().use { output ->
                            input.copyExactly(output, header.size)
                        }
                        target.applyMode(header.mode)
                    }

                    // LONG_NAME/LONG_LINK/PAX 已在上方 continue, 这里只有 OTHER 可达;
                    // 数据区统一由下方的非 FILE skip 跳过, 这里再 skip 会双重跳过导致后续 header 错位
                    TarEntryType.LONG_NAME,
                    TarEntryType.LONG_LINK,
                    TarEntryType.PAX,
                    TarEntryType.OTHER -> Unit
                }
                if (header.type != TarEntryType.FILE) {
                    input.skipFully(header.size)
                }
                input.skipFully(header.size.paddingSize())
                if (header.modTime > 0 && header.type != TarEntryType.SYMLINK) {
                    target.setLastModified(header.modTime * 1000)
                }
                entries++
                // 每个 entry 都回调会把 StateFlow 推送刷爆, 按时间节流
                val now = System.currentTimeMillis()
                if (now - lastProgressAt >= EXTRACT_PROGRESS_INTERVAL_MS) {
                    lastProgressAt = now
                    onProgress(
                        RootfsInstallProgress(
                            stage = RootfsInstallStage.EXTRACTING,
                            entriesExtracted = entries,
                            currentEntry = header.name,
                        )
                    )
                }
            }
        }
    }

    private fun createSymlink(root: File, target: File, linkName: String) {
        if (linkName.isBlank()) return
        val linkTarget = if (File(linkName).isAbsolute) {
            File(linkName)
        } else {
            val resolved = File(target.parentFile ?: root, linkName).canonicalFile
            val rootFile = root.canonicalFile
            require(resolved.path == rootFile.path || resolved.path.startsWith(rootFile.path + File.separator)) {
                "Symlink escapes rootfs: ${target.name}"
            }
            (target.parentFile ?: root).toPath().relativize(resolved.toPath()).toFile()
        }
        target.delete()
        Files.createSymbolicLink(target.toPath(), linkTarget.toPath())
    }

    private fun createHardLink(root: File, target: File, linkName: String) {
        if (linkName.isBlank()) return
        val source = root.safeResolve(linkName)
        if (!source.exists()) return
        target.delete()
        runCatching {
            Files.createLink(target.toPath(), source.toPath())
        }.recoverCatching { error ->
            if (error !is IOException &&
                error !is UnsupportedOperationException &&
                error !is SecurityException
            ) {
                throw error
            }
            source.copyTo(target, overwrite = true)
            target.setReadable(source.canRead(), false)
            target.setWritable(source.canWrite(), true)
            target.setExecutable(source.canExecute(), false)
        }.getOrThrow()
    }

    private fun InputStream.readTarHeader(): TarHeader? {
        val header = ByteArray(TAR_BLOCK_SIZE)
        val read = readFullyOrEnd(header)
        if (read == 0) return null
        if (read < TAR_BLOCK_SIZE) throw EOFException("Unexpected EOF while reading tar header")
        if (header.all { it == 0.toByte() }) return null

        val name = header.string(0, 100)
        val prefix = header.string(345, 155)
        val fullName = listOf(prefix, name)
            .filter { it.isNotBlank() }
            .joinToString("/")
        return TarHeader(
            name = normalizeTarPath(fullName),
            mode = header.octal(100, 8).toInt(),
            size = header.octal(124, 12),
            modTime = header.octal(136, 12),
            type = when (header[156].toInt().toChar()) {
                '0', '\u0000' -> TarEntryType.FILE
                '5' -> TarEntryType.DIRECTORY
                '2' -> TarEntryType.SYMLINK
                '1' -> TarEntryType.HARDLINK
                'L' -> TarEntryType.LONG_NAME
                'K' -> TarEntryType.LONG_LINK
                'x' -> TarEntryType.PAX
                else -> TarEntryType.OTHER
            },
            linkName = header.string(157, 100),
        )
    }

    private fun parsePax(text: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        var index = 0
        while (index < text.length) {
            val space = text.indexOf(' ', index)
            if (space < 0) break
            val length = text.substring(index, space).toIntOrNull() ?: break
            val end = (index + length).coerceAtMost(text.length)
            val record = text.substring(space + 1, end).trimEnd('\n')
            val equals = record.indexOf('=')
            if (equals > 0) {
                result[record.substring(0, equals)] = record.substring(equals + 1)
            }
            index += length
        }
        return result
    }

    // 协程取消时调用方通过 runInterruptible 将取消转成线程中断, 这里在阻塞循环中检测并尽早退出,
    // 避免离开页面后仍继续下载/解压并向已清空的 StateFlow 推送进度
    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) {
            throw InterruptedException("Rootfs install cancelled")
        }
    }

    private fun InputStream.copyExactly(output: java.io.OutputStream, bytes: Long) {
        val buffer = ByteArray(BUFFER_SIZE)
        var remaining = bytes
        while (remaining > 0) {
            checkInterrupted()
            val read = read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) throw EOFException("Unexpected EOF while extracting tar entry")
            output.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun InputStream.readExactly(bytes: Long): ByteArray {
        require(bytes <= Int.MAX_VALUE) { "Tar entry is too large to buffer: $bytes" }
        val buffer = ByteArray(bytes.toInt())
        val read = readFullyOrEnd(buffer)
        if (read != buffer.size) throw EOFException("Unexpected EOF while reading tar entry")
        return buffer
    }

    private fun InputStream.skipFully(bytes: Long) {
        var remaining = bytes
        while (remaining > 0) {
            checkInterrupted()
            val skipped = skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else if (read() >= 0) {
                remaining--
            } else {
                throw EOFException("Unexpected EOF while skipping tar data")
            }
        }
    }

    private fun InputStream.readFullyOrEnd(buffer: ByteArray): Int {
        var offset = 0
        while (offset < buffer.size) {
            val read = read(buffer, offset, buffer.size - offset)
            if (read < 0) break
            offset += read
        }
        return offset
    }

    private fun File.safeResolve(path: String): File {
        val normalized = normalizeTarPath(path)
        val root = canonicalFile
        val target = File(root, normalized).canonicalFile
        require(target.path == root.path || target.path.startsWith(root.path + File.separator)) {
            "Rootfs entry escapes target directory: $path"
        }
        return target
    }

    private fun File.applyMode(mode: Int) {
        setReadable(mode and 0b100_000_000 != 0, false)
        setWritable(mode and 0b010_000_000 != 0, true)
        setExecutable(mode and 0b001_000_000 != 0, false)
    }

    // 根目录条目（如 Alpine minirootfs 开头的 "./"）规范化后为空串，由解包循环跳过
    private fun normalizeTarPath(path: String): String {
        require(!path.contains('\u0000')) { "Rootfs entry path contains invalid character" }
        val segments = path
            .replace('\\', '/')
            .trim()
            .split('/')
            .filter { it.isNotEmpty() && it != "." }
        require(segments.none { it == ".." }) { "Rootfs entry escapes target directory: $path" }
        return segments.joinToString("/")
    }

    private fun ByteArray.string(offset: Int, length: Int): String {
        val end = (offset until offset + length)
            .firstOrNull { this[it] == 0.toByte() }
            ?: (offset + length)
        return copyOfRange(offset, end).toString(Charsets.UTF_8).trim()
    }

    private fun ByteArray.octal(offset: Int, length: Int): Long {
        val value = string(offset, length)
            .trim()
            .lowercase(Locale.US)
            .trimEnd('\u0000')
        return if (value.isBlank()) 0L else value.toLong(8)
    }

    private fun Long.paddingSize(): Long = (TAR_BLOCK_SIZE - (this % TAR_BLOCK_SIZE)).let {
        if (it == TAR_BLOCK_SIZE.toLong()) 0L else it
    }

    private fun Long.paddedTarSize(): Long = this + paddingSize()

    private data class TarHeader(
        val name: String,
        val mode: Int,
        val size: Long,
        val modTime: Long,
        val type: TarEntryType,
        val linkName: String,
    )

    private enum class TarEntryType {
        FILE,
        DIRECTORY,
        SYMLINK,
        HARDLINK,
        LONG_NAME,
        LONG_LINK,
        PAX,
        OTHER,
    }

    enum class ArchiveFormat(val extension: String) {
        TAR_GZ("tar.gz") {
            override fun wrapStream(input: InputStream): InputStream = GZIPInputStream(input)
        },
        TAR_XZ("tar.xz") {
            override fun wrapStream(input: InputStream): InputStream = XZInputStream(input)
        };

        abstract fun wrapStream(input: InputStream): InputStream

        companion object {
            fun fromUrl(url: String): ArchiveFormat {
                val path = url.substringBefore('?').substringBefore('#')
                return when {
                    path.endsWith(".tar.xz") || path.endsWith(".txz") -> TAR_XZ
                    else -> TAR_GZ
                }
            }

            fun fromFile(file: File): ArchiveFormat = fromUrl(file.name)
        }
    }

    companion object {
        private const val TAR_BLOCK_SIZE = 512
        private const val BUFFER_SIZE = 64 * 1024
        private const val PROGRESS_STEP_BYTES = 512 * 1024
        private const val EXTRACT_PROGRESS_INTERVAL_MS = 100L
        private const val CONNECT_TIMEOUT_MS = 30_000
        private const val CANCEL_POLL_MS = 100L
        private const val READ_TIMEOUT_MS = 60_000
        const val CACHE_SUBDIR = "rootfs_cache"

        private val cacheKeyLocks = ConcurrentHashMap<String, ReentrantLock>()

        fun cacheLockFor(cacheKey: String): ReentrantLock =
            cacheKeyLocks.computeIfAbsent(cacheKey) { ReentrantLock() }

        fun sha256File(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(BUFFER_SIZE)
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    digest.update(buf, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        private fun sha256String(text: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        fun downloadCacheSizeBytes(cacheDir: File): Long {
            val cacheRoot = File(cacheDir, CACHE_SUBDIR)
            if (!cacheRoot.isDirectory) return 0L
            return WorkspaceSafeDelete.directorySizeBytesNoFollow(cacheRoot)
        }

        /** Safely clears all cached rootfs tarballs under per-key locks, returning freed bytes. */
        fun cleanDownloadCache(cacheDir: File): Long {
            val cacheRoot = File(cacheDir, CACHE_SUBDIR)
            if (!cacheRoot.isDirectory) return 0L
            var freed = 0L
            val children = cacheRoot.listFiles().orEmpty()
            for (file in children) {
                val key = file.name.substringBefore(".part.")
                cacheLockFor(key).withLock {
                    if (file.exists()) {
                        val size = if (file.isFile) file.length() else WorkspaceSafeDelete.directorySizeBytesNoFollow(file)
                        if (WorkspaceSafeDelete.deleteTreeNoFollow(file)) {
                            freed += size
                        }
                    }
                }
            }
            return freed
        }

        /**
         * Recover-before-clean state machine for interrupted `swap` / `uninstall` transactions in [runtimeBaseDir].
         * NEVER deletes `shared.old.*` while `shared` is missing and `old` is the only intact system!
         * Returns the pending `promote` transaction (if any) for the DB layer to finish forward recovery.
         */
        fun recoverRuntimeTransactions(runtimeBaseDir: File, targetName: String = "shared"): WorkspaceRuntimeTxn? {
            if (!runtimeBaseDir.isDirectory) return null
            val targetDir = File(runtimeBaseDir, targetName)
            val txn = WorkspaceRuntimeTxn.read(runtimeBaseDir)

            if (txn != null) {
                when (txn.op) {
                    WorkspaceRuntimeTxn.OP_SWAP -> {
                        val staging = txn.stagingName?.let { File(runtimeBaseDir, it) }
                        val old = txn.oldName?.let { File(runtimeBaseDir, it) }
                        when {
                            WorkspaceManager.isUsableRootfs(targetDir) -> {
                                // Swap already landed: safe to clean residual old/staging.
                                staging?.let(WorkspaceSafeDelete::deleteTreeNoFollow)
                                old?.let(WorkspaceSafeDelete::deleteTreeNoFollow)
                            }
                            staging != null && WorkspaceRuntimeTxn.isMarkedComplete(staging) -> {
                                // Process died between target->old and staging->target with complete staging: roll forward.
                                if (targetDir.exists()) WorkspaceSafeDelete.deleteTreeNoFollow(targetDir)
                                if (staging.renameTo(targetDir)) {
                                    old?.let(WorkspaceSafeDelete::deleteTreeNoFollow)
                                }
                            }
                            old != null && WorkspaceManager.isUsableRootfs(old) -> {
                                // Staging incomplete, old is the only intact system: roll back!
                                if (targetDir.exists()) WorkspaceSafeDelete.deleteTreeNoFollow(targetDir)
                                if (old.renameTo(targetDir)) {
                                    staging?.let(WorkspaceSafeDelete::deleteTreeNoFollow)
                                }
                            }
                            else -> {
                                staging?.let(WorkspaceSafeDelete::deleteTreeNoFollow)
                                old?.let(WorkspaceSafeDelete::deleteTreeNoFollow)
                            }
                        }
                        WorkspaceRuntimeTxn.delete(runtimeBaseDir)
                    }

                    WorkspaceRuntimeTxn.OP_UNINSTALL -> {
                        txn.trashName?.let { WorkspaceSafeDelete.deleteTreeNoFollow(File(runtimeBaseDir, it)) }
                        WorkspaceRuntimeTxn.delete(runtimeBaseDir)
                    }

                    WorkspaceRuntimeTxn.OP_PROMOTE -> {
                        // Return to DB layer so it can roll forward DB commit if shared already moved.
                        return txn
                    }

                    else -> WorkspaceRuntimeTxn.delete(runtimeBaseDir)
                }
            }

            // Even without a txn file, recover any orphaned `targetName.old.*` if targetDir is missing!
            val orphans = runtimeBaseDir.listFiles().orEmpty()
            if (!WorkspaceManager.isUsableRootfs(targetDir)) {
                val completeStaging = orphans.firstOrNull {
                    it.name.startsWith("$targetName.staging.") && WorkspaceRuntimeTxn.isMarkedComplete(it)
                }
                val intactOld = orphans.firstOrNull {
                    it.name.startsWith("$targetName.old.") && WorkspaceManager.isUsableRootfs(it)
                }
                when {
                    completeStaging != null -> {
                        if (targetDir.exists()) WorkspaceSafeDelete.deleteTreeNoFollow(targetDir)
                        completeStaging.renameTo(targetDir)
                    }
                    intactOld != null -> {
                        if (targetDir.exists()) WorkspaceSafeDelete.deleteTreeNoFollow(targetDir)
                        intactOld.renameTo(targetDir)
                    }
                }
            }

            // Now safe to clean residual staging / old / trash directories.
            runtimeBaseDir.listFiles().orEmpty().forEach { entry ->
                val name = entry.name
                if (name.startsWith("$targetName.staging.") ||
                    name.startsWith("$targetName.old.") ||
                    name.startsWith("$targetName.trash.")
                ) {
                    WorkspaceSafeDelete.deleteTreeNoFollow(entry)
                }
            }
            return null
        }
    }
}
